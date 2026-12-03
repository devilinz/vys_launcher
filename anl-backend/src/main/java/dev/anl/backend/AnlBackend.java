package dev.anl.backend;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ANL Backend — invite-code auth + per-session key delivery (SPEC.md §5.1).
 *
 * Zero external dependencies; uses the JDK's built-in com.sun.net.httpserver.
 *
 * Usage:
 *   java -jar anl-backend.jar [port]
 *
 * Environment variables:
 *   ANL_BLOB_URL       URL to the .anlpack blob on a static host/CDN
 *   ANL_BLOB_SHA256    SHA-256 hex of that blob
 *   ANL_MOD_VERSION    version string to report (e.g. "1.0.1")
 *   ANL_MC_VERSION     Minecraft version (default "1.21.1")
 *   ANL_AES_KEY        32-byte AES key as 64 hex chars (NEVER commit a real key)
 *   ANL_INVITE_FILE    path to invite-codes JSON (default ./invite-codes.json)
 *   ANL_SESSION_TTL_S  session TTL in seconds (default 3600)
 *
 * Phase 1: offline-mode server, no Microsoft/Mojang auth.
 * Seam for real Mojang hasJoined verification is in validateSession().
 */
public class AnlBackend {

    // ---- config ----

    static final int    PORT         = Integer.parseInt(env("ANL_PORT", "3000"));
    static final long   TTL_S        = Long.parseLong(env("ANL_SESSION_TTL_S", "3600"));
    static final String BLOB_URL     = env("ANL_BLOB_URL", "http://localhost:3000/blob/decoy.anlpack");
    static final String BLOB_SHA256  = env("ANL_BLOB_SHA256", "");
    static final String MOD_VERSION  = env("ANL_MOD_VERSION", "1.0.0-decoy");
    static final String MC_VERSION   = env("ANL_MC_VERSION", "1.21.1");
    static final String AES_KEY_HEX  = env("ANL_AES_KEY", "a".repeat(64));
    static final Path   INVITE_FILE  = Path.of(env("ANL_INVITE_FILE", "invite-codes.json"));
    static final Path   BLOB_PATH    = Path.of("..", "anl-packager", "build", "decoy.anlpack");

    // ---- session store (in-process; use a DB in production) ----

    record Session(String id, String keyToken, long expiresAt, String username,
                   AtomicBoolean used) {}
    static final ConcurrentHashMap<String, Session> SESSIONS = new ConcurrentHashMap<>();

    // Cached SHA-256 of BLOB_PATH — computed once on first session request.
    private static volatile String cachedBlobSha256 = null;

    // ---- invite-code store (simple JSON file) ----

    record Invite(String code, String label, boolean active, int maxUses, int uses) {}

    // Lock that serializes the entire check-and-consume cycle to prevent double-spend.
    private static final Object INVITE_LOCK = new Object();

    static List<Invite> loadInvites() {
        try {
            String raw = Files.readString(INVITE_FILE);
            return parseInviteList(raw);
        } catch (IOException e) {
            System.err.println("[backend] could not load invite-codes.json: " + e.getMessage());
            return List.of();
        }
    }

    static void saveInvites(List<Invite> list) {
        var sb = new StringBuilder("[\n");
        for (int i = 0; i < list.size(); i++) {
            var iv = list.get(i);
            sb.append(String.format(
                "  { \"code\": \"%s\", \"label\": \"%s\", \"active\": %b, \"maxUses\": %d, \"uses\": %d }",
                iv.code, iv.label, iv.active, iv.maxUses, iv.uses));
            if (i < list.size() - 1) sb.append(",");
            sb.append("\n");
        }
        sb.append("]\n");
        try { Files.writeString(INVITE_FILE, sb.toString()); }
        catch (IOException e) { System.err.println("[backend] could not save invites: " + e.getMessage()); }
    }

    // ---- main ----

    public static void main(String[] args) throws Exception {
        // Warn about default test key
        if (AES_KEY_HEX.equals("a".repeat(64)))
            System.err.println("[backend] WARNING: using default test AES key — set ANL_AES_KEY in production");

        HttpServer server = HttpServer.create(new InetSocketAddress(PORT), 0);
        server.createContext("/session", new SessionHandler());
        server.createContext("/key",     new KeyHandler());
        server.createContext("/health",  new HealthHandler());
        if (Files.exists(BLOB_PATH))
            server.createContext("/blob/decoy.anlpack", new BlobHandler());
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();

        System.out.printf("[backend] listening on :%d%n", PORT);
        System.out.printf("[backend] blob URL   : %s%n", BLOB_URL);
        System.out.printf("[backend] invite file: %s%n", INVITE_FILE);
        System.out.printf("[backend] session TTL: %ds%n", TTL_S);
    }

    // ---- POST /session ----

    static class SessionHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            if (!ex.getRequestMethod().equals("POST")) { respond(ex, 405, "{\"error\":\"method not allowed\"}"); return; }
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String invite  = jsonField(body, "invite");
            String username = jsonField(body, "username");

            if (invite == null || username == null) { respond(ex, 400, "{\"error\":\"invite and username required\"}"); return; }

            // Entire check-and-consume is atomic to prevent two concurrent requests
            // from both passing the uses < maxUses check on the same invite code.
            final String[] labelHolder = {null};
            final String[] errorHolder = {null};
            synchronized (INVITE_LOCK) {
                List<Invite> invites = loadInvites();
                int idx = -1;
                for (int i = 0; i < invites.size(); i++) {
                    var iv2 = invites.get(i);
                    if (iv2.code.equals(invite) && iv2.active) { idx = i; break; }
                }
                if (idx < 0) { errorHolder[0] = "{\"error\":\"invalid or inactive invite code\"}"; }
                else {
                    Invite iv2 = invites.get(idx);
                    if (iv2.uses >= iv2.maxUses) { errorHolder[0] = "{\"error\":\"invite code exhausted\"}"; }
                    else {
                        List<Invite> updated = new ArrayList<>(invites);
                        updated.set(idx, new Invite(iv2.code, iv2.label, iv2.active, iv2.maxUses, iv2.uses + 1));
                        saveInvites(updated);
                        labelHolder[0] = iv2.label;
                    }
                }
            }
            if (errorHolder[0] != null) { respond(ex, 403, errorHolder[0]); return; }

            String sessionId = UUID.randomUUID().toString();
            String keyToken  = hexBytes(randomBytes(32));
            long   expiresAt = System.currentTimeMillis() / 1000 + TTL_S;
            SESSIONS.put(sessionId, new Session(sessionId, keyToken, expiresAt, username, new AtomicBoolean(false)));

            System.out.printf("[session] %s invited by '%s' -> session %s%n", username, labelHolder[0], sessionId);

            String sha256 = computeBlobSha256();
            String json = String.format(
                "{\"sessionId\":\"%s\",\"keyToken\":\"%s\",\"expiresAt\":%d," +
                "\"blobUrl\":\"%s\",\"blobSha256\":\"%s\",\"modVersion\":\"%s\",\"mcVersion\":\"%s\"}",
                sessionId, keyToken, expiresAt, BLOB_URL, sha256, MOD_VERSION, MC_VERSION);
            respond(ex, 200, json);
        }
    }

    // ---- GET /key?session=...&keyToken=... ----

    static class KeyHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            if (!ex.getRequestMethod().equals("GET")) { respond(ex, 405, "{\"error\":\"method not allowed\"}"); return; }
            Map<String, String> q = parseQuery(ex.getRequestURI().getQuery());
            String sessionId = q.get("session");
            String keyToken  = q.get("keyToken");
            if (sessionId == null || keyToken == null) { respond(ex, 400, "{\"error\":\"session and keyToken required\"}"); return; }

            Session s = SESSIONS.get(sessionId);
            if (s == null)                                      { respond(ex, 410, "{\"error\":\"session expired or not found\"}"); return; }
            if (!s.keyToken.equals(keyToken))                   { respond(ex, 403, "{\"error\":\"invalid keyToken\"}"); return; }
            if (System.currentTimeMillis() / 1000 > s.expiresAt) {
                SESSIONS.remove(sessionId);
                respond(ex, 410, "{\"error\":\"session expired\"}");
                return;
            }
            if (!s.used().compareAndSet(false, true)) { respond(ex, 403, "{\"error\":\"key already fetched\"}"); return; }

            System.out.printf("[key] delivered to session %s (%s)%n", sessionId, s.username);
            String json = String.format("{\"alg\":\"AES-256-GCM\",\"key\":\"%s\"}", AES_KEY_HEX);
            respond(ex, 200, json);
        }
    }

    // ---- GET /health ----

    static class HealthHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            if (!ex.getRequestMethod().equals("GET")) { respond(ex, 405, "{\"error\":\"method not allowed\"}"); return; }
            respond(ex, 200, String.format("{\"ok\":true,\"sessions\":%d}", SESSIONS.size()));
        }
    }

    // ---- GET /blob/decoy.anlpack (dev-only static serve) ----

    static class BlobHandler implements HttpHandler {
        @Override public void handle(HttpExchange ex) throws IOException {
            if (!ex.getRequestMethod().equals("GET")) { respond(ex, 405, "{\"error\":\"method not allowed\"}"); return; }
            byte[] data = Files.readAllBytes(BLOB_PATH);
            ex.getResponseHeaders().set("Content-Type", "application/octet-stream");
            ex.sendResponseHeaders(200, data.length);
            ex.getResponseBody().write(data);
            ex.close();
        }
    }

    // ---- helpers ----

    static void respond(HttpExchange ex, int code, String json) throws IOException {
        byte[] b = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    static String computeBlobSha256() {
        if (!BLOB_SHA256.isBlank()) return BLOB_SHA256;
        if (cachedBlobSha256 != null) return cachedBlobSha256;
        try {
            if (Files.exists(BLOB_PATH)) {
                byte[] d = Files.readAllBytes(BLOB_PATH);
                cachedBlobSha256 = hexBytes(MessageDigest.getInstance("SHA-256").digest(d));
                return cachedBlobSha256;
            }
        } catch (Exception ignored) {}
        return "";
    }

    static String jsonField(String json, String key) {
        // Minimal JSON string field parser — good enough for controlled input
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return null;
        i = json.indexOf(':', i + needle.length());
        if (i < 0) return null;
        i = json.indexOf('"', i + 1);
        if (i < 0) return null;
        int j = json.indexOf('"', i + 1);
        if (j < 0) return null;
        return json.substring(i + 1, j);
    }

    static Map<String, String> parseQuery(String query) {
        Map<String, String> m = new HashMap<>();
        if (query == null) return m;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) m.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                               URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    static List<Invite> parseInviteList(String json) {
        List<Invite> list = new ArrayList<>();
        // Split on object boundaries
        int start = 0;
        while ((start = json.indexOf('{', start)) >= 0) {
            int end = json.indexOf('}', start);
            if (end < 0) break;
            String obj = json.substring(start, end + 1);
            String code    = jsonField(obj, "code");
            String label   = jsonField(obj, "label");
            boolean active = obj.contains("\"active\": true") || obj.contains("\"active\":true");
            int maxUses    = parseIntField(obj, "maxUses", 1);
            int uses       = parseIntField(obj, "uses", 0);
            if (code != null) list.add(new Invite(code, label != null ? label : "", active, maxUses, uses));
            start = end + 1;
        }
        return list;
    }

    static int parseIntField(String json, String key, int def) {
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return def;
        i = json.indexOf(':', i + needle.length());
        if (i < 0) return def;
        i++;
        while (i < json.length() && (json.charAt(i) == ' ' || json.charAt(i) == '\t')) i++;
        int j = i;
        while (j < json.length() && Character.isDigit(json.charAt(j))) j++;
        try { return Integer.parseInt(json.substring(i, j)); } catch (NumberFormatException e) { return def; }
    }

    static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        new SecureRandom().nextBytes(b);
        return b;
    }

    static String hexBytes(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    static String env(String name, String def) {
        String v = System.getenv(name);
        return (v != null && !v.isBlank()) ? v : def;
    }
}
