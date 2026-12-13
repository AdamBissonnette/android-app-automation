package com.aaa.daemon.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** Hashing, and the backup + atomic swap that installs an update. */
public final class FileOps {
    private FileOps() {}

    public static String sha256(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            return hex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String hex(byte[] b) {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    /** True when the file's sha256 is expected (compared without regard to case). */
    public static boolean verify(File f, String expectedHex) throws IOException {
        return sha256(f).equalsIgnoreCase(expectedHex);
    }

    /**
     * Installs fresh over target. A current target is first copied to bak (through a temp file, so bak is never
     * half written); then fresh is renamed over target in one step, so target is always the old file or the new one.
     * fresh must be on the same filesystem as target.
     */
    public static void install(File fresh, File target, File bak) throws IOException {
        if (target.exists()) {
            File tmp = new File(bak.getPath() + ".tmp");
            Files.copy(target.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
            move(tmp, bak);
        }
        move(fresh, target);
    }

    /** Puts bak back over target in one step. bak stays. */
    public static void rollback(File target, File bak) throws IOException {
        if (!bak.exists()) throw new IOException("there is no backup " + bak.getName());
        File tmp = new File(target.getPath() + ".rollback");
        Files.copy(bak.toPath(), tmp.toPath(), StandardCopyOption.REPLACE_EXISTING);
        move(tmp, target);
    }

    private static void move(File from, File to) throws IOException {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
