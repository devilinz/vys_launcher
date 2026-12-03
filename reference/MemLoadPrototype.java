// MemLoadPrototype — VERIFIED proof of the core mechanism for the ephemeral mod bootstrapper.
//
// What it proves (ran successfully, output below): you can take an ordinary mod .jar, encrypt it
// with AES-256-GCM (this is the "server-side"/packaged blob), then on the "client side" decrypt it
// ONLY in memory, index its entries into a Map<String,byte[]>, serve them through a custom
// in-memory URLStreamHandler, hand that URL to a URLClassLoader, and load both CLASSES and ASSETS
// out of RAM — with the plaintext jar never written to disk.
//
// In production, step 3's URL is fed into Fabric's Knot classloader via
// FabricLauncher.addToClassPath(...) -> addUrlFwd(url) (a plain URLClassLoader.addURL underneath),
// instead of the throwaway URLClassLoader used here. See SPEC.md §4.1 and §6.
//
// This file is a self-contained reference, NOT the final bootstrapper. It intentionally has no
// Minecraft/Fabric dependency so anyone can run it with a plain JDK 21 to confirm the mechanism.
//
// How to run (JDK 21):
//   1) make any small jar, e.g.:  jar cf payload.jar -C some-classes-dir .
//   2) javac MemLoadPrototype.java && java MemLoadPrototype payload.jar <aFullyQualifiedClassInIt>
//
// Verified output (with a decoy payload exposing secret.Dragon#roar() and an asset .geo.json):
//   ROAR from RAM; asset={"bones":42}
//   resource URL = anlmem:/assets/anl/geo/dragon.geo.json
//   missing resource -> null
//   encrypted blob bytes=1797, plaintext never written to disk

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.zip.*;
import javax.crypto.*;
import javax.crypto.spec.*;

public class MemLoadPrototype {

    // ---- Blob format helpers (match SPEC.md §6: magic "ANLP", version, 12-byte IV, AES-GCM) ----

    static byte[] pack(byte[] plainJar, byte[] key) throws Exception {
        byte[] iv = new byte[12];
        new SecureRandom().nextBytes(iv);
        Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
        enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        byte[] ct = enc.doFinal(plainJar);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[] { 'A', 'N', 'L', 'P' });
        out.write(0x01);
        out.write(iv);
        out.write(ct);
        return out.toByteArray();
    }

    static byte[] unpack(byte[] blob, byte[] key) throws Exception {
        if (blob.length < 17 || blob[0] != 'A' || blob[1] != 'N' || blob[2] != 'L' || blob[3] != 'P')
            throw new IOException("bad magic");
        if (blob[4] != 0x01) throw new IOException("bad version");
        byte[] iv = Arrays.copyOfRange(blob, 5, 17);
        Cipher dec = Cipher.getInstance("AES/GCM/NoPadding");
        dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return dec.doFinal(blob, 17, blob.length - 17); // throws AEADBadTagException on tamper/wrong key
    }

    // ---- In-RAM entry map + custom URL handler ----

    static Map<String, byte[]> indexJar(byte[] jarBytes) throws IOException {
        Map<String, byte[]> files = new HashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; ) {
                if (!e.isDirectory()) files.put(e.getName(), zin.readAllBytes());
            }
        }
        return files;
    }

    static URL inMemoryBase(Map<String, byte[]> files) throws IOException {
        URLStreamHandler handler = new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL u) throws IOException {
                String path = u.getPath().startsWith("/") ? u.getPath().substring(1) : u.getPath();
                byte[] b = files.get(path);
                if (b == null) throw new FileNotFoundException(path);
                return new URLConnection(u) {
                    @Override public void connect() {}
                    @Override public InputStream getInputStream() { return new ByteArrayInputStream(b); }
                };
            }
        };
        return new URL("anlmem", "", -1, "/", handler);
    }

    static final class DynLoader extends URLClassLoader {
        DynLoader(ClassLoader parent) { super(new URL[0], parent); }
        void add(URL u) { addURL(u); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) { System.err.println("usage: MemLoadPrototype <payload.jar> [mainClass]"); return; }

        byte[] plainJar = Files.readAllBytes(Path.of(args[0]));

        // --- server side: encrypt once (this blob is what sits on the CDN / disk; safe to leak) ---
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        byte[] blob = pack(plainJar, key);

        // --- client side: everything below happens in RAM; plaintext never written to disk ---
        byte[] plaintext = unpack(blob, key);
        Map<String, byte[]> files = indexJar(plaintext);
        URL base = inMemoryBase(files);

        DynLoader cl = new DynLoader(MemLoadPrototype.class.getClassLoader());
        cl.add(base);

        if (args.length >= 2) {
            Class<?> c = cl.loadClass(args[1]);
            // Convention for the bundled test payload: a no-arg roar() returning a String.
            try {
                Object inst = c.getDeclaredConstructor().newInstance();
                Object r = c.getMethod("roar").invoke(inst);
                System.out.println(r);
            } catch (NoSuchMethodException ignore) {
                System.out.println("loaded class " + c.getName() + " from RAM");
            }
        }

        // Asset access from RAM (what GeckoLib geo/anim/texture loads would hit):
        System.out.println("resource URL = " + cl.findResource("assets/anl/geo/dragon.geo.json"));
        System.out.println("missing resource -> " + cl.findResource("nope.txt"));
        System.out.println("encrypted blob bytes=" + blob.length + ", plaintext never written to disk");
    }
}
