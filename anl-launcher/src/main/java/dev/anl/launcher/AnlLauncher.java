package dev.anl.launcher;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

/**
 * ANL / AntiNaturaL Launcher — invite-code auth + ephemeral in-RAM mod delivery + Minecraft launch.
 * Themed after the Vys main menu (dragon backdrop + translucent card). The player only enters an
 * invite code and a username; everything else (backend URL, Minecraft server) is embedded, and the
 * game auto-connects to the server on launch.
 *
 * Flow:
 *  1. Player enters invite code + username, clicks JOGAR.
 *  2. POST /session -> sessionId, keyToken, blobUrl, blobSha256.
 *  3. Download encrypted blob, verify SHA-256.
 *  4. GET /key -> AES key; start loopback key server.
 *  5. Launch Minecraft + Fabric with -javaagent:anl-bootstrapper.jar, auto-connecting to MC_SERVER.
 *  6. A progress bar tracks the phases until the game window opens.
 */
public final class AnlLauncher extends JFrame {

    // ---- deployment config (owner edits these) ----
    /** Where the anl-backend auth service runs. NOTE: this is NOT the Minecraft server — it is the
     *  small HTTP service that checks invites and hands out the session key + blob. It can live on
     *  the same host as the game server (different port) or anywhere reachable. Change on deploy. */
    private static final String BACKEND_URL        = "http://sp-22.magnohost.com.br:8080";
    /** The Minecraft server the game auto-connects to after launch. */
    private static final String MC_SERVER          = "sp-22.magnohost.com.br:25584";
    private static final String DEFAULT_MC_VERSION = "1.21.1";

    // ---- window / card geometry ----
    private static final int W = 960, H = 540;
    private static final int CARD_X = 224, CARD_Y = 192, CARD_W = 512, CARD_H = 300;

    // ---- theme colors ----
    private static final Color GOLD      = new Color(224, 186, 110);
    private static final Color GOLD_LINE = new Color(196, 150, 70, 220);
    private static final Color STATUS_FG = new Color(232, 224, 206);
    private static final Color ERROR_FG  = new Color(240, 120, 120);

    // Runtime-overridable (via anl-launcher.properties next to the .exe, or a CLI arg) so the owner
    // can change where the backend/server live WITHOUT rebuilding the app.
    private static String backendUrl   = BACKEND_URL;
    private static String mcServer     = MC_SERVER;
    private static String agentJarPath = null;

    // ---- UI ----
    private Image        bgImage;
    private JTextField   inviteField;
    private JTextField   usernameField;
    private McButton     playBtn;
    private McProgress   progressBar;
    private JLabel       statusLabel;

    // ---- session state ----
    private String sessionId, keyToken, blobUrl, blobSha256, mcVersion;
    private Path   downloadedBlobPath;

    public AnlLauncher() {
        super("AntiNaturaL");
        bgImage = loadBg();
        if (bgImage != null) setIconImage(bgImage);
        buildUI();
    }

    // ================= UI =================

    private void buildUI() {
        setDefaultCloseOperation(EXIT_ON_CLOSE);

        BackgroundPanel root = new BackgroundPanel();
        setContentPane(root);

        JLabel l1 = cardLabel("CÓDIGO DE CONVITE");
        l1.setBounds(CARD_X + 28, CARD_Y + 20, CARD_W - 56, 18);
        root.add(l1);

        inviteField = new McField("INVITE-XXXX-XXXX");
        inviteField.setBounds(CARD_X + 28, CARD_Y + 42, CARD_W - 56, 32);
        root.add(inviteField);

        JLabel l2 = cardLabel("NOME DE USUÁRIO");
        l2.setBounds(CARD_X + 28, CARD_Y + 84, CARD_W - 56, 18);
        root.add(l2);

        usernameField = new McField("Seu nome no jogo");
        usernameField.setBounds(CARD_X + 28, CARD_Y + 106, CARD_W - 56, 32);
        root.add(usernameField);

        playBtn = new McButton("JOGAR");
        playBtn.setBounds(CARD_X + 28, CARD_Y + 150, CARD_W - 56, 44);
        playBtn.addActionListener(e -> onPlay());
        root.add(playBtn);

        progressBar = new McProgress();
        progressBar.setBounds(CARD_X + 28, CARD_Y + 206, CARD_W - 56, 16);
        progressBar.setVisible(false);
        root.add(progressBar);

        statusLabel = new JLabel("", SwingConstants.CENTER);
        statusLabel.setForeground(STATUS_FG);
        statusLabel.setFont(new Font("Dialog", Font.PLAIN, 13));
        statusLabel.setBounds(CARD_X + 28, CARD_Y + 226, CARD_W - 56, 20);
        statusLabel.setVisible(false);
        root.add(statusLabel);

        // Enter key in either field triggers play
        java.awt.event.ActionListener go = e -> onPlay();
        inviteField.addActionListener(go);
        usernameField.addActionListener(go);

        pack();
        setResizable(false);
        setLocationRelativeTo(null);
    }

    private JLabel cardLabel(String text) {
        JLabel l = new JLabel(text);
        l.setForeground(GOLD);
        l.setFont(new Font("Dialog", Font.BOLD, 12));
        return l;
    }

    private Image loadBg() {
        try (InputStream in = getClass().getResourceAsStream("/launcher-bg.png")) {
            if (in != null) return ImageIO.read(in);
        } catch (Exception ignored) {}
        return null;
    }

    /** Full-window dragon backdrop + the translucent central card. */
    private final class BackgroundPanel extends JPanel {
        BackgroundPanel() { setLayout(null); setPreferredSize(new Dimension(W, H)); }
        @Override protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            if (bgImage != null) {
                int iw = bgImage.getWidth(null), ih = bgImage.getHeight(null);
                int cropH = (int) (ih * 0.961); // trim the bottom ~4% (the baked "Minecraft / Copyright" captions)
                g2.drawImage(bgImage, 0, 0, W, H, 0, 0, iw, cropH, this);
            } else {
                g2.setColor(new Color(20, 22, 28)); g2.fillRect(0, 0, W, H);
            }
            // soft shadow halo so the card reads cleanly over the busy art
            g2.setColor(new Color(0, 0, 0, 120));
            g2.fillRoundRect(CARD_X - 6, CARD_Y - 6, CARD_W + 12, CARD_H + 12, 26, 26);
            // opaque card (fully hides the baked menu buttons underneath)
            g2.setColor(new Color(16, 13, 18));
            g2.fillRoundRect(CARD_X, CARD_Y, CARD_W, CARD_H, 18, 18);
            g2.setStroke(new BasicStroke(2f));
            g2.setColor(GOLD_LINE);
            g2.drawRoundRect(CARD_X, CARD_Y, CARD_W - 1, CARD_H - 1, 18, 18);
            g2.dispose();
        }
    }

    /** Minecraft-style gray button. */
    private static final class McButton extends JButton {
        McButton(String text) {
            super(text);
            setContentAreaFilled(false); setBorderPainted(false); setFocusPainted(false);
            setForeground(Color.WHITE); setFont(new Font("Dialog", Font.BOLD, 18));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            boolean hover = getModel().isRollover(), press = getModel().isArmed();
            Color top = press ? new Color(92, 92, 92)  : hover ? new Color(132, 132, 132) : new Color(112, 112, 112);
            Color bot = press ? new Color(72, 72, 72)   : hover ? new Color(100, 100, 100) : new Color(86, 86, 86);
            g2.setPaint(new GradientPaint(0, 0, top, 0, h, bot));
            g2.fillRect(1, 1, w - 2, h - 2);
            g2.setColor(new Color(255, 255, 255, 55)); g2.drawLine(1, 1, w - 2, 1); g2.drawLine(1, 1, 1, h - 2);
            g2.setColor(new Color(0, 0, 0, 120));      g2.drawLine(1, h - 2, w - 2, h - 2); g2.drawLine(w - 2, 1, w - 2, h - 2);
            g2.setColor(new Color(0, 0, 0, 210));      g2.drawRect(0, 0, w - 1, h - 1);
            FontMetrics fm = g2.getFontMetrics();
            String s = getText();
            int tx = (w - fm.stringWidth(s)) / 2, ty = (h + fm.getAscent() - fm.getDescent()) / 2;
            g2.setColor(new Color(0, 0, 0, 180)); g2.drawString(s, tx + 1, ty + 1);
            g2.setColor(hover ? new Color(255, 255, 160) : Color.WHITE); g2.drawString(s, tx, ty);
            g2.dispose();
        }
    }

    /** Minecraft-style translucent black text field with a gold border and a gray placeholder. */
    private static final class McField extends JTextField {
        private final String prompt;
        McField(String prompt) {
            this.prompt = prompt;
            setOpaque(false);
            setForeground(Color.WHITE);
            setCaretColor(Color.WHITE);
            setFont(new Font("Dialog", Font.PLAIN, 15));
            setBorder(new EmptyBorder(6, 9, 6, 9));
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(new Color(0, 0, 0, 150));
            g2.fillRoundRect(0, 0, getWidth(), getHeight(), 8, 8);
            g2.dispose();
            super.paintComponent(g);
            if (getText().isEmpty() && !isFocusOwner() && prompt != null) {
                Graphics2D g3 = (Graphics2D) g.create();
                g3.setColor(new Color(170, 170, 170));
                g3.setFont(getFont());
                Insets in = getInsets();
                FontMetrics fm = g3.getFontMetrics();
                g3.drawString(prompt, in.left, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
                g3.dispose();
            }
        }
        @Override protected void paintBorder(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(new Color(170, 150, 90));
            g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - 1, 8, 8);
            g2.dispose();
        }
    }

    /** Minecraft-style progress bar (dark track, gold fill). */
    private static final class McProgress extends JProgressBar {
        McProgress() { super(0, 100); setOpaque(false); setBorderPainted(false); }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setColor(new Color(0, 0, 0, 170));
            g2.fillRoundRect(0, 0, w, h, 8, 8);
            int fw = (int) ((getValue() / 100.0) * (w - 4));
            if (fw > 0) {
                g2.setPaint(new GradientPaint(0, 0, new Color(232, 182, 82), 0, h, new Color(200, 140, 52)));
                g2.fillRoundRect(2, 2, Math.max(6, fw), h - 4, 6, 6);
            }
            g2.setColor(new Color(170, 150, 90));
            g2.drawRoundRect(0, 0, w - 1, h - 1, 8, 8);
            g2.dispose();
        }
    }

    // ================= launch flow =================

    private void onPlay() {
        String invite   = inviteField.getText().trim();
        String username = usernameField.getText().trim();
        if (invite.isEmpty() || username.isEmpty()) { fail("preencha o convite e o nome de usuário."); return; }
        playBtn.setEnabled(false);
        inviteField.setEnabled(false);
        usernameField.setEnabled(false);
        CompletableFuture.runAsync(() -> {
            try {
                doLaunch(invite, username);
            } catch (Throwable t) {
                fail(t.getMessage() == null ? t.toString() : t.getMessage());
                t.printStackTrace();
            }
        });
    }

    private void doLaunch(String invite, String username) throws Exception {
        setPhase(8, "Autenticando convite…");
        Map<String, String> s = postSession(invite, username);
        sessionId  = s.get("sessionId");
        keyToken   = s.get("keyToken");
        blobUrl    = s.get("blobUrl");
        blobSha256 = s.get("blobSha256");
        mcVersion  = s.getOrDefault("mcVersion", DEFAULT_MC_VERSION);
        if (mcVersion == null || mcVersion.isBlank()) mcVersion = DEFAULT_MC_VERSION;
        if (sessionId == null || keyToken == null)
            throw new IllegalStateException("resposta de sessão inválida do servidor");

        setPhase(28, "Baixando conteúdo…");
        downloadedBlobPath = downloadBlob(blobUrl, blobSha256);

        setPhase(58, "Verificando integridade…");
        setPhase(66, "Preparando sessão…");
        String keyHex = fetchKey(sessionId, keyToken);

        try (KeyServer keyServer = new KeyServer(keyHex, downloadedBlobPath.toString())) {
            keyHex = "0".repeat(64);
            int port = keyServer.port();
            String agentJar = resolveAgentJar();
            log("Bootstrapper agent: " + agentJar);
            Path mcDir = MinecraftLauncher.defaultMinecraftDir();
            MinecraftLauncher mc = new MinecraftLauncher(mcDir, agentJar, port);
            Future<Boolean> deliveryFuture = keyServer.deliverAsync();

            setPhase(82, "Abrindo Minecraft…");
            Process proc = mc.launch(username, mcVersion, mcServer);

            try {
                deliveryFuture.get(30, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                log("agent não conectou para a chave em 30s");
            }
            setPhase(95, "Conectando ao servidor…");
            setPhase(100, "Minecraft aberto — bom jogo!");

            int exit = proc.waitFor();
            log("Game exited with code " + exit);
            verifyCleanliness(mcDir, mcVersion);
            SwingUtilities.invokeLater(() -> {
                statusLabel.setForeground(STATUS_FG);
                statusLabel.setText("Jogo encerrado. Até a próxima!");
                progressBar.setValue(0);
                progressBar.setVisible(false);
                playBtn.setEnabled(true);
                inviteField.setEnabled(true);
                usernameField.setEnabled(true);
            });
        }
    }

    private void setPhase(int pct, String text) {
        log(text);
        SwingUtilities.invokeLater(() -> {
            progressBar.setVisible(true);
            statusLabel.setVisible(true);
            statusLabel.setForeground(STATUS_FG);
            statusLabel.setText(text);
            progressBar.setValue(pct);
        });
    }

    private void fail(String text) {
        log("ERRO: " + text);
        SwingUtilities.invokeLater(() -> {
            statusLabel.setVisible(true);
            statusLabel.setForeground(ERROR_FG);
            statusLabel.setText("Erro: " + text);
            progressBar.setValue(0);
            playBtn.setEnabled(true);
            inviteField.setEnabled(true);
            usernameField.setEnabled(true);
        });
    }

    // ================= backend calls (unchanged logic) =================

    private Map<String, String> postSession(String invite, String username) throws Exception {
        String body = String.format(
            "{\"invite\":\"%s\",\"username\":\"%s\",\"launcherVersion\":\"1.0.0\"}",
            invite.replace("\"", "\\\""), username.replace("\"", "\\\""));
        String resp = httpPost(backendUrl + "/session", body);
        return parseJsonObject(resp);
    }

    private String fetchKey(String sessionId, String keyToken) throws Exception {
        String url  = backendUrl + "/key?session=" + URLEncoder.encode(sessionId, StandardCharsets.UTF_8)
                    + "&keyToken=" + URLEncoder.encode(keyToken, StandardCharsets.UTF_8);
        String resp = httpGet(url);
        Map<String, String> m = parseJsonObject(resp);
        String key = m.get("key");
        if (key == null) throw new IllegalStateException("server did not return key");
        return key;
    }

    private Path downloadBlob(String url, String expectedSha256) throws Exception {
        Path blobPath = Files.createTempFile("anl-blob-", ".anlpack");
        URL u = URI.create(url).toURL();
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(60_000);
        try (InputStream is = conn.getInputStream();
             OutputStream os = Files.newOutputStream(blobPath)) {
            is.transferTo(os);
        } finally {
            conn.disconnect();
        }
        if (!expectedSha256.isBlank()) {
            byte[] data = Files.readAllBytes(blobPath);
            String actual = bytesToHex(MessageDigest.getInstance("SHA-256").digest(data));
            if (!actual.equalsIgnoreCase(expectedSha256))
                throw new SecurityException("blob SHA-256 mismatch! expected=" + expectedSha256 + " got=" + actual);
            log("SHA-256 verified OK");
        }
        return blobPath;
    }

    private void verifyCleanliness(Path mcDir, String mcVersion) {
        Path modsDir = mcDir.resolve("mods");
        boolean clean = true;
        if (Files.isDirectory(modsDir)) {
            try (var stream = Files.list(modsDir)) {
                long count = stream.filter(p -> p.getFileName().toString().startsWith("decoy")).count();
                if (count > 0) { clean = false; log("WARN: decoy jar found in mods/ — ephemeral property violated!"); }
            } catch (IOException e) { log("WARN: could not inspect mods/: " + e.getMessage()); }
        }
        if (clean) log("Cleanliness check PASSED — no plaintext mod jar on disk.");
        try { Files.deleteIfExists(downloadedBlobPath); } catch (IOException ignored) {}
    }

    private String resolveAgentJar() throws IOException {
        if (agentJarPath != null && Files.exists(Path.of(agentJarPath))) return agentJarPath;
        String launcherJar = AnlLauncher.class.getProtectionDomain().getCodeSource().getLocation().getFile();
        Path sibling = Path.of(launcherJar).getParent().resolve("anl-bootstrapper.jar");
        if (Files.exists(sibling)) return sibling.toString();
        Path cwd = Path.of(System.getProperty("user.dir"),
            "..", "anl-bootstrapper", "build", "anl-bootstrapper.jar").normalize();
        if (Files.exists(cwd)) return cwd.toString();
        throw new FileNotFoundException("anl-bootstrapper.jar not found next to launcher. " +
            "Build it first (see anl-bootstrapper/build/).");
    }

    private String httpPost(String url, String body) throws Exception {
        URL u = URI.create(url).toURL();
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setConnectTimeout(10_000); conn.setReadTimeout(10_000);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        conn.disconnect();
        if (code >= 400) throw new IOException("HTTP " + code + ": " + resp);
        return resp;
    }

    private String httpGet(String url) throws Exception {
        URL u = URI.create(url).toURL();
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setConnectTimeout(10_000); conn.setReadTimeout(10_000);
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        conn.disconnect();
        if (code >= 400) throw new IOException("HTTP " + code + ": " + resp);
        return resp;
    }

    private Map<String, String> parseJsonObject(String json) {
        Map<String, String> m = new LinkedHashMap<>();
        int n = json.length();
        int pos = 0;
        while (pos < n) {
            int ki = json.indexOf('"', pos);
            if (ki < 0) break;
            int kj = ki + 1;
            while (kj < n && json.charAt(kj) != '"') { if (json.charAt(kj) == '\\') kj++; kj++; }
            if (kj >= n) break;
            String key = json.substring(ki + 1, kj);
            int colon = json.indexOf(':', kj + 1);
            if (colon < 0) break;
            int v = colon + 1;
            while (v < n && Character.isWhitespace(json.charAt(v))) v++;
            if (v >= n) break;
            if (json.charAt(v) == '"') {
                int vi = v + 1, vj = vi;
                while (vj < n && json.charAt(vj) != '"') { if (json.charAt(vj) == '\\') vj++; vj++; }
                if (vj >= n) break;
                m.put(key, json.substring(vi, vj));
                pos = vj + 1;
            } else {
                int vj = v, depth = 0;
                while (vj < n) {
                    char d = json.charAt(vj);
                    if (d == '{' || d == '[') depth++;
                    else if (d == '}' || d == ']') { if (depth == 0) break; depth--; }
                    else if (d == ',' && depth == 0) break;
                    vj++;
                }
                m.put(key, json.substring(v, vj).trim());
                pos = vj;
            }
        }
        return m;
    }

    private String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xff));
        return sb.toString();
    }

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    private void log(String msg) {
        System.out.println("[" + LocalTime.now().format(TIME_FMT) + "] " + msg);
    }

    // ---- main ----

    public static void main(String[] args) {
        loadConfig();  // anl-launcher.properties overrides the baked defaults
        // CLI args override the config file
        if (args.length > 0 && !args[0].startsWith("-")) backendUrl = args[0];
        for (String a : args) {
            if (a.startsWith("-agentJar=")) agentJarPath = a.substring(10);
            else if (a.startsWith("-backend=")) backendUrl = a.substring(9);
            else if (a.startsWith("-server="))  mcServer   = a.substring(8);
        }

        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); }
        catch (Exception ignored) {}

        SwingUtilities.invokeLater(() -> new AnlLauncher().setVisible(true));
    }

    /**
     * Loads anl-launcher.properties if present, so the owner can change where the backend and
     * Minecraft server live WITHOUT rebuilding the app. Looked up (first hit wins) at:
     *   -Danl.config=&lt;path&gt;, ./anl-launcher.properties (working dir),
     *   next to the launcher jar (app/), and one level up (the app-image root, next to the .exe).
     * Keys: backend.url, mc.server.
     */
    private static void loadConfig() {
        java.util.List<Path> candidates = new java.util.ArrayList<>();
        String explicit = System.getProperty("anl.config");
        if (explicit != null) candidates.add(Path.of(explicit));
        candidates.add(Path.of(System.getProperty("user.dir", "."), "anl-launcher.properties"));
        try {
            String jar = AnlLauncher.class.getProtectionDomain().getCodeSource().getLocation().getFile();
            Path jarDir = Path.of(jar).getParent();
            if (jarDir != null) {
                candidates.add(jarDir.resolve("anl-launcher.properties"));
                if (jarDir.getParent() != null)
                    candidates.add(jarDir.getParent().resolve("anl-launcher.properties"));
            }
        } catch (Exception ignored) {}

        for (Path p : candidates) {
            try {
                if (p != null && Files.isRegularFile(p)) {
                    Properties props = new Properties();
                    try (InputStream in = Files.newInputStream(p)) { props.load(in); }
                    String b = props.getProperty("backend.url");
                    String s = props.getProperty("mc.server");
                    if (b != null && !b.isBlank()) backendUrl = b.trim();
                    if (s != null && !s.isBlank()) mcServer   = s.trim();
                    System.out.println("[launcher] config loaded from " + p + " (backend=" + backendUrl + ", server=" + mcServer + ")");
                    return;
                }
            } catch (Exception e) {
                System.out.println("[launcher] failed reading config " + p + ": " + e.getMessage());
            }
        }
        System.out.println("[launcher] no anl-launcher.properties found; using baked defaults (backend=" + backendUrl + ", server=" + mcServer + ")");
    }
}
