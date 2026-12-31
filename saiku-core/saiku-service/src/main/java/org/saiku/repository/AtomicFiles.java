/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.repository;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/**
 * Replaces a file's content in one step (saiku#2748): the new content goes to a temporary file in
 * the same folder, which is then renamed over the target. A concurrent reader sees the old content
 * or the new content, never an empty or partial file, and a failed write leaves the old content.
 */
public final class AtomicFiles {

    /** A Windows reader can hold the target open for a moment, which refuses the rename. */
    private static final int RENAME_ATTEMPTS = 50;

    private static final long RENAME_RETRY_MILLIS = 10;

    /** Writes the new content. */
    @FunctionalInterface
    public interface ContentWriter {
        void writeTo(OutputStream out) throws IOException;
    }

    private AtomicFiles() {}

    public static void write(Path target, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        write(target, out -> out.write(bytes));
    }

    public static void write(Path target, ContentWriter content) throws IOException {
        // Replace the file a symbolic link points at, not the link.
        Path real = Files.exists(target) ? target.toRealPath() : target.toAbsolutePath();
        // Hidden, and with an extension no loader looks for, so a leftover is never read as content.
        Path tmp = real.resolveSibling(".saiku-" + UUID.randomUUID() + ".tmp");
        try {
            // Not Files.createTempFile: that is owner-only, and the file should get the usual mode.
            try (OutputStream out = Files.newOutputStream(tmp, StandardOpenOption.CREATE_NEW)) {
                content.writeTo(out);
            }
            keepPermissions(real, tmp);
            if (!rename(tmp, real)) {
                // The target cannot be replaced by a rename (a file that is itself a mount point).
                try (InputStream in = Files.newInputStream(tmp);
                        OutputStream out = Files.newOutputStream(real)) {
                    in.transferTo(out);
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** An operator may have tightened the file's mode; a rename must not loosen it again. */
    private static void keepPermissions(Path from, Path to) throws IOException {
        if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            Files.setPosixFilePermissions(to, Files.getPosixFilePermissions(from));
        } catch (UnsupportedOperationException e) {
            // Not a POSIX file system: the new file inherits the folder's permissions.
        }
    }

    /** False when this target can never be replaced by a rename. */
    private static boolean rename(Path tmp, Path target) throws IOException {
        if (Files.isDirectory(target)) {
            throw new IOException("Is a directory");
        }
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
                return true;
            } catch (AccessDeniedException e) {
                if (attempt >= RENAME_ATTEMPTS) {
                    throw e;
                }
                try {
                    Thread.sleep(RENAME_RETRY_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                return true;
            } catch (java.nio.file.FileSystemException e) {
                return false;
            }
        }
    }
}
