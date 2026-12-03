package dev.anl.pack;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import javax.crypto.*;
import javax.crypto.spec.*;

/**
 * CLI tool for creating and verifying .anlpack blobs (SPEC.md §6).
 *
 * Usage:
 *   pack   <input.jar>  <output.anlpack>  <key-hex-64chars>
 *   unpack <input.anlpack> <output.jar>   <key-hex-64chars>
 *   genkey
 *   sha256 <file>
 *
 * Blob format (SPEC.md §6):
 *   offset  0: magic   "ANLP"       (4 bytes)
 *   offset  4: version 0x01         (1 byte)
 *   offset  5: iv                   (12 bytes, random per pack)
 *   offset 17: ciphertext || tag    (AES-256-GCM, 128-bit tag)
 */
public class AnlPackager {

    static final byte[] MAGIC = {'A', 'N', 'L', 'P'};
    static final byte VERSION = 0x01;
    static final int IV_LEN = 12;
    static final int TAG_BITS = 128;

    public static void main(String[] args) throws Exception {
        if (args.length == 0) { usage(); return; }
        switch (args[0]) {
            case "pack"   -> pack(args);
            case "unpack" -> unpack(args);
            case "genkey" -> genKey();
            case "sha256" -> sha256(args);
            default       -> usage();
        }
    }

    // ---- pack ----

    static void pack(String[] args) throws Exception {
        if (args.length != 4) { System.err.println("pack <input.jar> <output.anlpack> <key-hex>"); System.exit(1); }
        byte[] plain = Files.readAllBytes(Path.of(args[1]));
        byte[] key   = hexToBytes(args[3]);
        checkKey(key);
        byte[] blob  = encrypt(plain, key);
        Files.write(Path.of(args[2]), blob);
        System.out.printf("packed %d bytes -> %d bytes blob%n  sha256=%s%n",
                plain.length, blob.length, sha256Hex(blob));
    }

    // ---- unpack ----

    static void unpack(String[] args) throws Exception {
        if (args.length != 4) { System.err.println("unpack <input.anlpack> <output.jar> <key-hex>"); System.exit(1); }
        byte[] blob = Files.readAllBytes(Path.of(args[1]));
        byte[] key  = hexToBytes(args[3]);
        checkKey(key);
        byte[] plain = decrypt(blob, key);
        Files.write(Path.of(args[2]), plain);
        System.out.printf("unpacked %d bytes -> %d bytes jar%n", blob.length, plain.length);
    }

    // ---- genkey ----

    static void genKey() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        System.out.println(HexFormat.of().formatHex(key));
    }

    // ---- sha256 ----

    static void sha256(String[] args) throws Exception {
        if (args.length != 2) { System.err.println("sha256 <file>"); System.exit(1); }
        byte[] data = Files.readAllBytes(Path.of(args[1]));
        System.out.println(sha256Hex(data));
    }

    // ---- crypto helpers ----

    public static byte[] encrypt(byte[] plain, byte[] key) throws Exception {
        byte[] iv = new byte[IV_LEN];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        byte[] ct = c.doFinal(plain);
        ByteArrayOutputStream out = new ByteArrayOutputStream(5 + IV_LEN + ct.length);
        out.write(MAGIC);
        out.write(VERSION);
        out.write(iv);
        out.write(ct);
        return out.toByteArray();
    }

    public static byte[] decrypt(byte[] blob, byte[] key) throws Exception {
        validate(blob);
        byte[] iv = Arrays.copyOfRange(blob, 5, 5 + IV_LEN);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        return c.doFinal(blob, 5 + IV_LEN, blob.length - 5 - IV_LEN);
    }

    static void validate(byte[] blob) throws IOException {
        if (blob.length < 5 + IV_LEN + TAG_BITS / 8)
            throw new IOException("blob too short");
        for (int i = 0; i < 4; i++)
            if (blob[i] != MAGIC[i]) throw new IOException("bad magic");
        if (blob[4] != VERSION) throw new IOException("unsupported version: " + blob[4]);
    }

    static String sha256Hex(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    static byte[] hexToBytes(String hex) {
        return HexFormat.of().parseHex(hex);
    }

    static void checkKey(byte[] key) {
        if (key.length != 32) throw new IllegalArgumentException("key must be 32 bytes (64 hex chars)");
    }

    static void usage() {
        System.err.println("""
                anl-packager — .anlpack blob tool (SPEC.md §6)
                  genkey                                      generate a fresh 256-bit key (hex)
                  pack   <input.jar>  <out.anlpack> <key-hex> encrypt jar -> blob
                  unpack <in.anlpack> <output.jar>  <key-hex> decrypt blob -> jar
                  sha256 <file>                               print SHA-256 of a file
                """);
        System.exit(1);
    }
}
