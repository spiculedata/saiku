/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** saiku#2782 */
public class SessionCredentialsTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void storedSessionsGoWhenTheUsersOrTheDemoModeChange() throws Exception {
        Path home = folder.getRoot().toPath();
        Path users = home.resolve("users.properties");
        Files.writeString(users, "admin=a,ROLE_ADMIN\nbob=b,ROLE_USER\n");
        assertEquals("unknown origin", 1, removed(home, users, false));
        assertEquals("unchanged", 0, removed(home, users, false));
        Files.writeString(users, "# comment\nbob=b,ROLE_USER\nadmin=a,ROLE_ADMIN\n");
        assertEquals("same rows", 0, removed(home, users, false));
        Files.writeString(users, "admin=a,ROLE_ADMIN\nbob=c,ROLE_USER\n");
        assertEquals("a new password", 1, removed(home, users, false));
        assertEquals("demo mode on", 1, removed(home, users, true));
        assertEquals("demo mode off", 1, removed(home, users, false));
        assertEquals("the bundled users", 1, removed(home, null, false));
        assertEquals("unchanged", 0, removed(home, null, false));
    }

    private static int removed(Path home, Path users, boolean demo) throws Exception {
        Files.createDirectories(home.resolve("sessions"));
        Files.writeString(home.resolve("sessions/1_id"), "session");
        return SessionCredentials.removeStale(home, users, demo);
    }

    @Test
    public void theSamePasswordKeepsItsRow() throws Exception {
        Path users = folder.getRoot().toPath().resolve("users.properties");
        SaikuLauncher.ServeCommand.writeAdminUsersFile(users, "one");
        String row = SaikuLauncher.ServeCommand.readAdminValue(users);
        SaikuLauncher.ServeCommand.writeAdminUsersFile(users, "one");
        assertEquals(row, SaikuLauncher.ServeCommand.readAdminValue(users));
        SaikuLauncher.ServeCommand.writeAdminUsersFile(users, "two");
        assertNotEquals(row, SaikuLauncher.ServeCommand.readAdminValue(users));
    }
}
