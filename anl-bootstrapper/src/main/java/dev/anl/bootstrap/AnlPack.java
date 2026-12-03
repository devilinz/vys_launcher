package dev.anl.bootstrap;

import java.io.*;
import java.util.Arrays;
import javax.crypto.*;
import javax.crypto.spec.*;

/**
 * .anlpack decrypt (SPEC.md §6).
 * Mirrors AnlPackager.decrypt() — same format, no external dependency.
 */
public final class AnlPack {

    static final byte[] MAGIC   = {'A', 'N', 'L', 'P'};
    static final byte   VERSION = 0x01;
    static final int    IV_LEN  = 12;
    static final int    TAG_BITS = 128;

    private AnlPack() {}

    public static byte[] decrypt(byte[] blob, byte[] key) throws Exception {
        if (blob.length < 5 + IV_LEN + TAG_BITS / 8)
            throw new IOException("blob too short (min " + (5 + IV_LEN + TAG_BITS / 8) + " bytes)");
        for (int i = 0; i < 4; i++)
            if (blob[i] != MAGIC[i]) throw new IOException("bad magic");
        if (blob[4] != VERSION)
            throw new IOException("unsupported .anlpack version: " + blob[4]);

        byte[] iv = Arrays.copyOfRange(blob, 5, 5 + IV_LEN);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
               new GCMParameterSpec(TAG_BITS, iv));
        return c.doFinal(blob, 5 + IV_LEN, blob.length - 5 - IV_LEN);
    }

    public static byte[] hexToBytes(String hex) {
        if (hex == null || hex.length() != 64)
            throw new IllegalArgumentException("AES key must be 64 hex chars (32 bytes)");
        byte[] b = new byte[32];
        for (int i = 0; i < 32; i++)
            b[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        return b;
    }

    // Zeroes the key material from a byte array in place.
    public static void zero(byte[] b) {
        if (b != null) Arrays.fill(b, (byte) 0);
    }
}
