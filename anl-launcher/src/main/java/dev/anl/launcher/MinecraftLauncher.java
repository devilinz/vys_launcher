package dev.anl.launcher;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * Builds and starts the Minecraft + Fabric Loader process.
 *
 * Assumes Fabric Loader is already installed via the standard Minecraft launcher.
 * Reads the version JSON from the Minecraft data directory to build proper arguments.
 *
 * Phase 1 (offline mode): no Microsoft/Mojang auth — uses the provided username directly.
 * The game server runs in offline-mode with username as the identity.
 */
public final class MinecraftLauncher {

    private final Path minecraftDir;
    private final String agentJarPath;
    private final int keyPort;

    /** @param minecraftDir  ~/.minecraft or %APPDATA%/.minecraft
     *  @param agentJarPath  absolute path to anl-bootstrapper.jar
     *  @param keyPort       port of our loopback key server
     */
    public MinecraftLauncher(Path minecraftDir, String agentJarPath, int keyPort) {
        this.minecraftDir  = minecraftDir;
        this.agentJarPath  = agentJarPath;
        this.keyPort       = keyPort;
    }

    /**
     * Launches Minecraft with Fabric and the bootstrapper agent.
     *
     * @param username      player username (Phase 1: not validated against Mojang)
     * @param mcVersion     Minecraft version string, e.g. "1.21.1"
     * @param serverAddress host[:port] to auto-connect to on launch, or null/blank to open the menu
     * @return the launched Process
     */
    public Process launch(String username, String mcVersion, String serverAddress) throws Exception {
        Path versionsDir = minecraftDir.resolve("versions");

        // Find the Fabric Loader version for this MC version
        Path fabricVersion = findFabricVersion(versionsDir, mcVersion);
        if (fabricVersion == null)
            throw new IllegalStateException("Fabric Loader for Minecraft " + mcVersion +
                " not found in " + versionsDir + ". Please install it via the official Minecraft Launcher first.");

        // Parse the version JSON
        String versionJson = Files.readString(fabricVersion.resolve(fabricVersion.getFileName() + ".json"));
        String mainClass   = extractField(versionJson, "mainClass");
        List<String> gameArgs = parseGameArguments(versionJson, username, mcVersion);
        List<String> jvmArgs  = parseJvmArguments(versionJson, minecraftDir, fabricVersion);
        String classpath      = buildClasspath(versionJson, minecraftDir, fabricVersion);

        List<String> cmd = new ArrayList<>();
        cmd.add(ProcessHandle.current().info().command().orElse("java"));

        // Our bootstrapper agent args
        cmd.add("-javaagent:" + agentJarPath);
        cmd.add("-Danl.agentJar=" + agentJarPath);
        cmd.add("-Danl.keyPort=" + keyPort);

        // JVM args from Fabric version JSON
        cmd.addAll(jvmArgs);

        // Standard Minecraft memory / options
        cmd.add("-Xmx2G");
        cmd.add("-XX:+UseG1GC");
        cmd.add("-XX:+ParallelRefProcEnabled");
        cmd.add("-XX:MaxGCPauseMillis=200");

        cmd.add("-cp");
        cmd.add(classpath);
        cmd.add(mainClass);
        cmd.addAll(gameArgs);

        // Auto-connect straight to the server (1.20.5+ Quick Play), skipping the menus.
        if (serverAddress != null && !serverAddress.isBlank()) {
            cmd.add("--quickPlayMultiplayer");
            cmd.add(serverAddress);
        }

        System.out.println("[launcher] launching: " + String.join(" ", cmd.subList(0, Math.min(cmd.size(), 8))) + " ...");

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(minecraftDir.toFile());
        pb.inheritIO();
        return pb.start();
    }

    private Path findFabricVersion(Path versionsDir, String mcVersion) throws IOException {
        if (!Files.isDirectory(versionsDir)) return null;
        try (var stream = Files.list(versionsDir)) {
            return stream
                .filter(p -> {
                    String name = p.getFileName().toString();
                    return name.startsWith("fabric-loader-") && name.endsWith(mcVersion)
                        && Files.isRegularFile(p.resolve(name + ".json"));
                })
                .findFirst()
                .orElse(null);
        }
    }

    private String extractField(String json, String key) {
        String needle = "\"" + key + "\"";
        int i = json.indexOf(needle);
        if (i < 0) return "";
        i = json.indexOf(':', i + needle.length());
        if (i < 0) return "";
        i = json.indexOf('"', i + 1);
        if (i < 0) return "";
        int j = json.indexOf('"', i + 1);
        return j < 0 ? "" : json.substring(i + 1, j);
    }

    private List<String> parseGameArguments(String json, String username, String mcVersion) {
        List<String> args = new ArrayList<>();

        // Determine the assets index (vanilla version == mcVersion, e.g. "1.21.1")
        String vanillaId = extractField(json, "inheritsFrom");
        if (vanillaId.isBlank()) vanillaId = mcVersion;
        String assetsIndex = vanillaId; // asset index name matches the vanilla version id

        // Deterministic offline UUID derived from username (Minecraft offline convention)
        String offlineUuid = offlineUuid(username);

        // Required offline-mode game args (Phase 1)
        args.addAll(List.of(
            "--username",    username,
            "--version",     mcVersion,
            "--gameDir",     minecraftDir.toString(),
            "--assetsDir",   minecraftDir.resolve("assets").toString(),
            "--assetsIndex", assetsIndex,
            "--uuid",        offlineUuid,
            "--accessToken", "0",
            "--userType",    "legacy",
            "--versionType", "release"
        ));
        return args;
    }

    private List<String> parseJvmArguments(String json, Path mcDir, Path fabricVersion) {
        List<String> args = new ArrayList<>();

        // Natives directory
        Path nativesDir = fabricVersion.resolve(fabricVersion.getFileName() + "-natives");
        args.add("-Djava.library.path=" + nativesDir);

        // Required --add-opens for Minecraft 1.17+ on Java 16+
        // These are always present in Fabric/vanilla 1.21.1 version JSON.
        // We hardcode the standard set so the game works even if parsing fails.
        args.addAll(List.of(
            "--add-opens", "java.base/java.lang=ALL-UNNAMED",
            "--add-opens", "java.base/java.net=ALL-UNNAMED",        // needed by Bridge.addUrlDirect
            "--add-opens", "java.base/java.nio=ALL-UNNAMED",
            "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED",
            "--add-opens", "java.base/java.io=ALL-UNNAMED",
            "--add-opens", "java.base/java.util=ALL-UNNAMED",
            "--add-opens", "java.base/java.util.jar=ALL-UNNAMED",
            "--add-opens", "java.base/java.util.zip=ALL-UNNAMED",
            "--add-opens", "jdk.naming.dns/com.sun.jndi.dns=java.naming",
            "--add-modules", "jdk.naming.dns"
        ));

        args.add("-Dminecraft.launcher.brand=anl-launcher");
        args.add("-Dminecraft.launcher.version=1.0.0");

        // Log4j safe config
        Path log4jConfig = mcDir.resolve("assets/log_configs/client-1.12.xml");
        if (Files.exists(log4jConfig))
            args.add("-Dlog4j.configurationFile=" + log4jConfig);

        return args;
    }

    private String buildClasspath(String json, Path mcDir, Path fabricVersion) throws IOException {
        List<String> entries = new ArrayList<>();

        // Collect library paths from this version JSON
        collectLibraryPaths(json, mcDir, entries);

        // Follow inheritsFrom chain (Fabric -> vanilla 1.21.1)
        String inheritsFrom = extractField(json, "inheritsFrom");
        if (!inheritsFrom.isBlank()) {
            Path parentDir  = mcDir.resolve("versions").resolve(inheritsFrom);
            Path parentJson = parentDir.resolve(inheritsFrom + ".json");
            if (Files.exists(parentJson)) {
                String parentContent = Files.readString(parentJson);
                collectLibraryPaths(parentContent, mcDir, entries);
                // Add the vanilla client jar
                Path cj = parentDir.resolve(inheritsFrom + ".jar");
                if (Files.exists(cj)) entries.add(cj.toString());
            }
        }

        // Also try the Fabric version jar itself (usually empty but present)
        String fabricId = extractField(json, "id");
        if (!fabricId.isBlank()) {
            Path fj = fabricVersion.resolve(fabricId + ".jar");
            if (Files.exists(fj)) entries.add(fj.toString());
        }

        if (entries.isEmpty()) {
            // Fallback: wildcard the fabric version dir
            entries.add(fabricVersion.toString() + "/*");
        }

        return String.join(File.pathSeparator, entries);
    }

    private void collectLibraryPaths(String json, Path mcDir, List<String> out) {
        int libIdx = json.indexOf("\"libraries\"");
        if (libIdx < 0) return;
        int bracket = json.indexOf('[', libIdx);
        if (bracket < 0) return;
        int pos = bracket;
        while (true) {
            int pathIdx = json.indexOf("\"path\"", pos);
            if (pathIdx < 0) break;
            int colon = json.indexOf(':', pathIdx);
            if (colon < 0) break;
            int open  = json.indexOf('"', colon + 1);
            int close = json.indexOf('"', open + 1);
            if (open < 0 || close < 0) break;
            String relPath = json.substring(open + 1, close);
            Path libPath = mcDir.resolve("libraries").resolve(relPath);
            if (Files.exists(libPath) && !out.contains(libPath.toString()))
                out.add(libPath.toString());
            pos = close + 1;
        }
    }

    // Deterministic offline UUID (matches what vanilla offline-mode computes)
    private static String offlineUuid(String username) {
        try {
            byte[] hash = java.security.MessageDigest.getInstance("MD5")
                .digest(("OfflinePlayer:" + username).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x30);  // version 3
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);  // variant
            return String.format("%08x-%04x-%04x-%04x-%012x",
                byteRange(hash, 0, 4), byteRange(hash, 4, 2),
                byteRange(hash, 6, 2), byteRange(hash, 8, 2),
                byteRange(hash, 10, 6));
        } catch (Exception e) { return "00000000-0000-0000-0000-000000000000"; }
    }

    private static long byteRange(byte[] b, int off, int len) {
        long v = 0;
        for (int i = 0; i < len; i++) v = (v << 8) | (b[off + i] & 0xff);
        return v;
    }

    // ---- static helper: locate default .minecraft directory ----

    public static Path defaultMinecraftDir() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (os.contains("win")) {
            String appdata = System.getenv("APPDATA");
            if (appdata != null) return Path.of(appdata, ".minecraft");
        } else if (os.contains("mac")) {
            return Path.of(System.getProperty("user.home"), "Library", "Application Support", "minecraft");
        }
        return Path.of(System.getProperty("user.home"), ".minecraft");
    }
}
