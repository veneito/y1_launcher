package com.themoon.y1;

import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

final class VerifiedUpload {
    private VerifiedUpload() {}

    static final long MIN_FREE_BYTES = 64L << 20; // always leave this much free on the card

    static final class NoSpaceException extends IOException {
        NoSpaceException(String m) { super(m); }
    }

    // Removes upload temp files a killed process left behind. Run only while no upload can be active (server start).
    static void sweep(File dir, int depth) {
        File[] files = dir.listFiles();
        if (files == null || depth > 8) return;
        for (File f : files) {
            if (f.isDirectory()) sweep(f, depth + 1);
            else if (f.getName().startsWith(".y1-upload-") && f.getName().endsWith(".part")) f.delete();
        }
    }

    static void store(File root, String directory, String name, InputStream input,
                      int length, String expectedSha256) throws IOException {
        if (length < 0 || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("Invalid upload");
        }
        if (expectedSha256 != null && !expectedSha256.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("Invalid SHA-256 digest");
        }

        File canonicalRoot = root.getCanonicalFile();
        File targetDir = new File(canonicalRoot, directory).getCanonicalFile();
        File target = new File(targetDir, name);
        if ((!targetDir.equals(canonicalRoot)
                && !targetDir.getPath().startsWith(canonicalRoot.getPath() + File.separator))
                || !target.equals(target.getCanonicalFile())) {
            throw new IllegalArgumentException("Invalid upload path");
        }
        if (!targetDir.isDirectory() && !targetDir.mkdirs() && !targetDir.isDirectory()) {
            throw new IOException("Could not create upload directory");
        }

        if (length > targetDir.getUsableSpace() - MIN_FREE_BYTES) throw new NoSpaceException("Not enough free space");

        MessageDigest digest = null;
        if (expectedSha256 != null) {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 unavailable", e);
            }
        }

        File staged = File.createTempFile(".y1-upload-", ".part", targetDir);
        try {
            try (FileOutputStream output = new FileOutputStream(staged)) {
                byte[] buffer = new byte[65536]; // fewer wakeups than 8 KB while music plays
                int remaining = length;
                while (remaining > 0) {
                    int count = input.read(buffer, 0, Math.min(buffer.length, remaining));
                    if (count == -1) throw new EOFException("Incomplete upload");
                    output.write(buffer, 0, count);
                    if (digest != null) digest.update(buffer, 0, count);
                    remaining -= count;
                }
                if (digest != null) {
                    StringBuilder actual = new StringBuilder(64);
                    for (byte value : digest.digest()) {
                        actual.append(String.format(Locale.US, "%02x", value & 0xff));
                    }
                    if (!expectedSha256.equalsIgnoreCase(actual.toString())) {
                        throw new IllegalArgumentException("Upload digest mismatch");
                    }
                }
                output.getFD().sync();
            }
            // vfat's rename will not overwrite: move the old copy aside, commit, and put it back if the commit fails.
            File previous = null;
            if (target.isDirectory()) throw new IllegalArgumentException("Target is a directory");
            if (target.exists()) {
                previous = new File(targetDir, ".y1-old-" + System.nanoTime() + ".part");
                if (!target.renameTo(previous)) throw new IOException("Could not replace existing file");
            }
            if (!staged.renameTo(target)) {
                if (previous != null) previous.renameTo(target);
                throw new IOException("Could not commit upload");
            }
            if (previous != null) previous.delete();
        } finally {
            if (staged.exists()) staged.delete();
        }
    }
}

