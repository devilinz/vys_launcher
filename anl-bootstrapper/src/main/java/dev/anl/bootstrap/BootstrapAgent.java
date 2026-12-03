package dev.anl.bootstrap;

import java.io.*;
import java.lang.instrument.*;
import java.nio.file.*;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

/**
 * Java agent premain — the entry point of the bootstrapper (SPEC.md §5.3, Strategy B).
 *
 * Attached by the launcher via -javaagent:anl-bootstrapper.jar
 *
 * Agent args (all passed via system properties to avoid argv exposure):
 *   -Danl.keyPort=<port>    loopback port where launcher's key server listens (production)
 *   -Danl.agentJar=<path>   absolute path to this agent jar (for bootstrap CL registration)
 *   -Danl.localBlob=<path>  TEST ONLY: decrypt this local .anlpack instead of fetching a key
 *   -Danl.key=<hex>         TEST ONLY: the 64-hex AES key for -Danl.localBlob
 *
 * Sequence:
 *  1. Add this jar to the bootstrap classloader so Bridge is visible everywhere.
 *  2. Install KnotHook ClassFileTransformer.
 *  3. Connect to launcher key server (loopback), receive AES key + blob path.
 *  4. Decrypt blob -> plaintext jar bytes -> store in Bridge.decryptedJarBytes.
 *  5. Zero the key from memory.
 *
 * From this point, Fabric Loader starts (Knot.init()). KnotHook fires at the right
 * moments and Bridge callbacks do the actual injection.
 */
public final class BootstrapAgent {

    public static void premain(String agentArgs, Instrumentation inst) {
        System.out.println("[ANL] bootstrapper agent started");

        // 1. Make ONLY the Bridge classes visible on the bootstrap classloader, so the bytecode we
        //    inject into Fabric's Knot classes can resolve Bridge from any classloader. We extract a
        //    tiny Bridge-only jar rather than appending the whole agent jar: the agent bundles ASM
        //    (used by KnotHook at premain time, on the system classloader), and putting ASM on the
        //    bootstrap classloader would shadow the loader's/mixin's own ASM across the entire JVM.
        String agentJarPath = System.getProperty("anl.agentJar");
        if (agentJarPath != null) {
            try {
                File bridgeJar = extractBridgeJar(agentJarPath);
                inst.appendToBootstrapClassLoaderSearch(new JarFile(bridgeJar));
                System.out.println("[ANL] Bridge classes added to bootstrap classloader: " + bridgeJar);
            } catch (IOException e) {
                System.err.println("[ANL] WARN: could not add Bridge to bootstrap CL: " + e.getMessage());
            }
        } else {
            System.err.println("[ANL] WARN: -Danl.agentJar not set; Bridge may not be visible in Knot context");
        }

        // 2. Install ClassFileTransformer before any Fabric class is loaded.
        inst.addTransformer(new KnotHook(), false);
        System.out.println("[ANL] KnotHook transformer installed");

        // 3a. TEST MODE: if a local blob + key are supplied, decrypt straight from disk and skip the
        //     launcher key-server handshake entirely. Gated purely on both properties being present,
        //     so the production loopback path (3b) is unchanged when they are absent. Used by the
        //     dev `runClient` road test to exercise the in-RAM load without the launcher/backend.
        String localBlob = System.getProperty("anl.localBlob");
        String localKey  = System.getProperty("anl.key");
        if (localBlob != null && localKey != null) {
            byte[] key = null;
            try {
                key = AnlPack.hexToBytes(localKey.trim());
                byte[] blob = Files.readAllBytes(Path.of(localBlob));
                byte[] plain = AnlPack.decrypt(blob, key);
                Bridge.decryptedJarBytes = plain;
                System.out.printf("[ANL] [LOCAL TEST MODE] blob decrypted: %d bytes -> %d bytes plaintext jar%n",
                                  blob.length, plain.length);
            } catch (Exception e) {
                System.err.println("[ANL] FATAL: local blob decryption failed: " + e.getMessage());
                AnlPack.zero(key);
                return;
            }
            AnlPack.zero(key);
            System.out.println("[ANL] key material zeroed from memory");
            return;
        }

        // 3b. PRODUCTION: receive key + blob path from launcher over loopback.
        int keyPort;
        try {
            keyPort = Integer.parseInt(System.getProperty("anl.keyPort", "0"));
        } catch (NumberFormatException e) {
            System.err.println("[ANL] FATAL: -Danl.keyPort is not a valid integer: " + e.getMessage());
            return;
        }
        if (keyPort <= 0) {
            System.err.println("[ANL] FATAL: -Danl.keyPort not set; cannot receive decryption key");
            return;
        }

        KeyReceiver.KeyAndBlob keyAndBlob;
        try {
            keyAndBlob = new KeyReceiver(keyPort).receive(10_000);
            System.out.println("[ANL] key and blob path received from launcher");
        } catch (Exception e) {
            System.err.println("[ANL] FATAL: failed to receive key from launcher: " + e.getMessage());
            return;
        }

        // 4. Load and decrypt the blob.
        byte[] key = keyAndBlob.key();
        try {
            byte[] blob = Files.readAllBytes(Path.of(keyAndBlob.blobPath()));
            byte[] plain = AnlPack.decrypt(blob, key);
            Bridge.decryptedJarBytes = plain;
            System.out.printf("[ANL] blob decrypted: %d bytes -> %d bytes plaintext jar%n",
                              blob.length, plain.length);
        } catch (Exception e) {
            System.err.println("[ANL] FATAL: blob decryption failed: " + e.getMessage());
            AnlPack.zero(key);
            return;
        }

        // 5. Zero the key — plaintext lives in Bridge.decryptedJarBytes but key is gone.
        AnlPack.zero(key);
        System.out.println("[ANL] key material zeroed from memory");
    }

    // agentmain allows re-attach (nice-to-have, same logic)
    public static void agentmain(String args, Instrumentation inst) {
        premain(args, inst);
    }

    /**
     * Write a temp jar containing ONLY dev/anl/bootstrap/Bridge*.class (Bridge plus its inner
     * classes), copied from the agent jar. Bridge has no dependencies outside java.base, so this
     * is all that the injected Knot bytecode needs on the bootstrap classloader — and it keeps the
     * bundled ASM off the bootstrap CL.
     */
    private static File extractBridgeJar(String agentJarPath) throws IOException {
        File out = File.createTempFile("anl-bridge", ".jar");
        out.deleteOnExit();
        try (JarFile in = new JarFile(agentJarPath);
             JarOutputStream jos = new JarOutputStream(new BufferedOutputStream(new FileOutputStream(out)))) {
            var entries = in.entries();
            while (entries.hasMoreElements()) {
                var e = entries.nextElement();
                String n = e.getName();
                if (n.startsWith("dev/anl/bootstrap/Bridge") && n.endsWith(".class")) {
                    jos.putNextEntry(new ZipEntry(n));
                    try (InputStream is = in.getInputStream(e)) { is.transferTo(jos); }
                    jos.closeEntry();
                }
            }
        }
        return out;
    }
}
