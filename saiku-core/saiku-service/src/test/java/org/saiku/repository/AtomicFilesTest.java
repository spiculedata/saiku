/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** saiku#2748: a repository file is replaced in one step. */
public class AtomicFilesTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void a_reader_only_ever_sees_a_complete_version() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("report.saiku");
        String a = "a".repeat(300_000);
        String b = "b".repeat(200_000);
        AtomicFiles.write(file, a);
        Thread writer = new Thread(() -> {
            for (int i = 0; i < 300; i++) {
                try {
                    AtomicFiles.write(file, i % 2 == 0 ? b : a);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        });
        writer.start();
        do {
            String seen = Files.readString(file);
            assertTrue("partial read of " + seen.length() + " characters", seen.equals(a) || seen.equals(b));
        } while (writer.isAlive());
        writer.join();
    }

    @Test
    public void a_failed_write_keeps_the_old_content_and_leaves_nothing_behind() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("report.saiku");
        AtomicFiles.write(file, "old");
        try {
            AtomicFiles.write(file, out -> {
                out.write("half".getBytes(StandardCharsets.UTF_8));
                throw new IOException("disk full");
            });
            fail("the failure must reach the caller");
        } catch (IOException expected) {
            assertEquals("disk full", expected.getMessage());
        }
        assertEquals("old", Files.readString(file));
        try (Stream<Path> files = Files.list(tmp.getRoot().toPath())) {
            assertEquals("no temporary file may stay behind", 1, files.count());
        }
    }

    @Test
    public void a_symbolic_link_stays_a_link() throws Exception {
        Path target = tmp.newFolder("elsewhere").toPath().resolve("real.txt");
        Files.writeString(target, "old");
        Path link = Files.createSymbolicLink(tmp.getRoot().toPath().resolve("link.txt"), target);
        AtomicFiles.write(link, "new");
        assertTrue(Files.isSymbolicLink(link));
        assertEquals("new", Files.readString(target));
    }

    @Test
    public void the_files_mode_is_kept() throws Exception {
        Path file = tmp.getRoot().toPath().resolve("secret.sds");
        Files.writeString(file, "old");
        org.junit.Assume.assumeTrue(Files.getFileStore(file).supportsFileAttributeView("posix"));
        var ownerOnly = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
        Files.setPosixFilePermissions(file, ownerOnly);
        AtomicFiles.write(file, "new");
        assertEquals(ownerOnly, Files.getPosixFilePermissions(file));
    }
}
