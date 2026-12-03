package dev.anl.bootstrap;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

/**
 * Receives the AES key (and blob path) from the launcher over a localhost loopback socket.
 *
 * Protocol (simple line-based):
 *   <- "READY\n"           (server sends first)
 *   -> "KEY <hex64>\n"     (launcher sends 64-hex-char key)
 *   -> "BLOB <path>\n"     (launcher sends absolute path to .anlpack file)
 *   -> "GO\n"              (launcher signals done)
 *   <- "ACK\n"             (server acknowledges)
 *
 * The launcher starts the server socket and passes the port to the agent via
 * -Danl.keyPort=<port>. The agent connects and reads the key + blob path.
 *
 * The key is NEVER passed via argv (world-readable via jps -v / /proc).
 * The key is zeroed from memory via AnlPack.zero() after use.
 */
public final class KeyReceiver {

    private final int port;

    public KeyReceiver(int port) {
        this.port = port;
    }

    public record KeyAndBlob(byte[] key, String blobPath) {}

    /**
     * Connects to the launcher's key server and receives the key + blob path.
     * Blocks until the data arrives or the timeout elapses.
     */
    public KeyAndBlob receive(int timeoutMs) throws Exception {
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), timeoutMs);
            sock.setSoTimeout(timeoutMs);
            var in  = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            var out = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true);

            // Read READY
            String ready = in.readLine();
            if (!"READY".equals(ready)) throw new IOException("unexpected handshake: " + ready);

            String keyHex = null;
            String blobPath = null;

            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("KEY "))  keyHex   = line.substring(4).trim();
                if (line.startsWith("BLOB ")) blobPath = line.substring(5).trim();
                if ("GO".equals(line)) break;
            }
            out.println("ACK");

            if (keyHex == null)   throw new IOException("launcher did not send KEY");
            if (blobPath == null) throw new IOException("launcher did not send BLOB");

            byte[] key = AnlPack.hexToBytes(keyHex);
            return new KeyAndBlob(key, blobPath);
        }
    }
}
