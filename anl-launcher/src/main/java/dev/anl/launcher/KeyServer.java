package dev.anl.launcher;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/**
 * Launcher-side loopback key server (counterpart to bootstrapper's KeyReceiver).
 *
 * Binds to a random loopback port, waits for the agent to connect,
 * delivers KEY + BLOB path, then closes. The port number is passed to the
 * agent via -Danl.keyPort=<port>.
 *
 * The key is NEVER in argv — the launcher passes it over this private socket.
 */
public final class KeyServer implements AutoCloseable {

    private final ServerSocket serverSocket;
    private final String keyHex;
    private final String blobPath;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "anl-key-server");
        t.setDaemon(true);
        return t;
    });

    public KeyServer(String keyHex, String blobPath) throws IOException {
        this.keyHex   = keyHex;
        this.blobPath = blobPath;
        // Bind to loopback on a random OS-assigned port
        this.serverSocket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        this.serverSocket.setSoTimeout(30_000); // 30s for agent to connect
    }

    /** Port the agent should connect to (pass via -Danl.keyPort=<port>). */
    public int port() { return serverSocket.getLocalPort(); }

    /**
     * Accepts one connection and delivers the key asynchronously.
     * Returns a future that completes with true on success, false on failure.
     */
    public Future<Boolean> deliverAsync() {
        return executor.submit(() -> {
            try (Socket sock = serverSocket.accept()) {
                var out = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8), true);
                var in  = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
                out.println("READY");
                out.println("KEY " + keyHex);
                out.println("BLOB " + blobPath);
                out.println("GO");
                String ack = in.readLine();
                return "ACK".equals(ack);
            } catch (Exception e) {
                System.err.println("[launcher] key server error: " + e.getMessage());
                return false;
            }
        });
    }

    @Override public void close() throws IOException {
        executor.shutdownNow();
        serverSocket.close();
    }
}
