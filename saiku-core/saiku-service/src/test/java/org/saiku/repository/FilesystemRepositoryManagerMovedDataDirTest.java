/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.repository;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.saiku.service.user.UserService;
import org.saiku.service.util.RepositoryPaths;
import org.saiku.service.util.exception.SaikuServiceException;

/** saiku#2784 and saiku#2786: which ACL entry decides, and what a deleted user leaves. */
public class FilesystemRepositoryManagerMovedDataDirTest {

    private static final List<String> USER = List.of("ROLE_USER");
    private static final List<String> ADMIN = List.of("ROLE_USER", "ROLE_ADMIN");
    private static final String REPORT = "/legacyreports/salaries.saiku";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private FilesystemRepositoryManager manager;

    @Before
    @After
    public void forgetTheManager() throws Exception {
        Field instance = FilesystemRepositoryManager.class.getDeclaredField("ref");
        instance.setAccessible(true);
        instance.set(null, null);
    }

    private FilesystemRepositoryManager start(File datadir) throws Exception {
        forgetTheManager();
        new File(datadir, "unknown/etc").mkdirs();
        UserService users = new UserService();
        users.setAdminRoles(List.of("ROLE_ADMIN"));
        manager = FilesystemRepositoryManager.getFilesystemRepositoryManager(
                datadir.getAbsolutePath(), "ROLE_USER", null, false);
        manager.start(users);
        return manager;
    }

    private File aPrivateReport() throws Exception {
        File datadir = tmp.newFolder("old");
        start(datadir).saveFile("SALARIES", REPORT, "admin", "nt:saikufiles", ADMIN);
        manager.setACL(REPORT, "{\"owner\":\"alice\",\"type\":\"PRIVATE\"}", "admin", ADMIN);
        assertOnlyAliceReads();
        return datadir;
    }

    private void assertOnlyAliceReads() throws Exception {
        assertEquals("SALARIES", manager.getFile(REPORT, "alice", USER));
        assertEquals("refused", read(REPORT, "bob"));
    }

    private String read(String path, String user) {
        try {
            String content = manager.getFile(path, user, USER);
            return content == null || content.isEmpty() ? "refused" : content;
        } catch (Exception refused) {
            return "refused";
        }
    }

    @Test
    public void aPrivateFileStaysPrivateAfterTheDataDirectoryMoved() throws Exception {
        File moved = new File(tmp.getRoot(), "new");
        assertTrue(aPrivateReport().renameTo(moved));
        start(moved);
        assertOnlyAliceReads();
        start(moved);
        assertOnlyAliceReads();
    }

    @Test
    public void alsoWhenTheNewPlaceIsInsideTheOldOne() throws Exception {
        File old = aPrivateReport();
        File between = new File(tmp.getRoot(), "between");
        assertTrue(old.renameTo(between));
        File moved = new File(old, "unknown/data");
        assertTrue(moved.getParentFile().mkdirs());
        assertTrue(between.renameTo(moved));
        start(moved);
        assertOnlyAliceReads();
        start(moved);
        assertOnlyAliceReads();
    }

    /** A server that was moved and started with an earlier version has the entry of /homes twice. */
    @Test
    public void alsoWhenAnEarlierVersionHasAlreadyStartedInTheNewPlace() throws Exception {
        File moved = new File(tmp.getRoot(), "new");
        assertTrue(aPrivateReport().renameTo(moved));
        File homes = new File(moved, "unknown/homes");
        File acl = new File(homes, "acl.json");
        ObjectMapper json = new ObjectMapper();
        ObjectNode entries = (ObjectNode) json.readTree(acl);
        entries.set(homes.getCanonicalPath(), entries.elements().next());
        json.writeValue(acl, entries);
        start(moved);
        assertOnlyAliceReads();
        assertEquals(1, json.readTree(acl).size());
    }

    @Test
    public void aNewAccountDoesNotGetTheHomeOfADeletedOne() throws Exception {
        start(tmp.newFolder("repo")).createUser("bob");
        String file = "/homes/bob/sub/secret.saiku";
        manager.saveFile("SECRET", file, "bob", "nt:saikufiles", USER);
        assertEquals("SECRET", manager.getFile(file, "bob", USER));

        assertTrue(manager.archiveHome("bob"));
        manager.createUser("bob");

        assertEquals(List.of(), RepositoryPaths.files(manager.getAllFiles(List.of("saiku"), "bob", USER)));
        assertEquals(List.of(), RepositoryPaths.files(manager.getAllFiles(List.of("saiku"), "admin", ADMIN)));
        File[] archive = new File(tmp.getRoot(), "repo/unknown/etc/.deleted-homes").listFiles();
        assertNotNull(archive);
        assertEquals(1, archive.length);
        assertEquals("SECRET", Files.readString(archive[0].toPath().resolve("sub/secret.saiku")));
        String archived = "/etc/.deleted-homes/" + archive[0].getName() + "/sub/secret.saiku";
        assertEquals("SECRET", manager.getFile(archived, "admin", ADMIN));
        assertEquals("refused", read(archived, "bob"));
        assertFalse(manager.archiveHome("nobody"));
        assertFalse(manager.archiveHome(".."));
        assertFalse(manager.archiveHome("../datasources"));
    }

    /** On Windows a backslash is a separator: the ACL of the folder that is written to decides. */
    @Test
    public void theAclOfTheResolvedFolderDecides() throws Exception {
        File datadir = tmp.newFolder("repo");
        start(datadir).createUser("bob");
        manager.createUser("alice");
        for (String content : new String[] {"X", null}) {
            try {
                manager.saveFile(content, "homes/bob/..\\alice\\x.saikudash", "bob", "nt:saikufiles", USER);
            } catch (SaikuServiceException refused) {
                // Windows
            }
            assertFalse(new File(datadir, "unknown/homes/alice/x.saikudash").exists());
        }
        manager.saveFile("X", "homes/bob/new/../y.saikudash/", "bob", "nt:saikufiles", USER);
        assertTrue(new File(datadir, "unknown/homes/bob/y.saikudash").isFile());
        assertThrows(
                SaikuServiceException.class,
                () -> manager.saveFile("X", "welcome.saikudash", "bob", "nt:saikufiles", USER));
        assertThrows(SaikuServiceException.class, () -> manager.saveFile(null, "/", "bob", "nt:saikufiles", USER));
    }
}
