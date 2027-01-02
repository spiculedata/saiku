/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.saiku.database.JdbcUserDAO;
import org.saiku.database.dto.SaikuUser;
import org.saiku.repository.RepositoryFileObject;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.datasource.RepositoryFileListener;
import org.saiku.service.util.RepositoryStub;
import org.saiku.service.util.exception.SaikuServiceException;

/** saiku#2786: what a deleted user leaves must not pass to a new account with the same name. */
public class UserServiceRemovalTest {

    private final List<String> events = new ArrayList<>();
    private final SaikuUser bob = new SaikuUser();
    private boolean diskFull;

    private final RepositoryStub repository = new RepositoryStub()
            .on(
                    "getFiles",
                    args -> args.length == 4 && args[3].equals("homes/bob")
                            ? List.of(new RepositoryFileObject(
                                    "d", "#d", "saikudash", "/homes/bob/d.saikudash", List.of()))
                            : List.of())
            .on("archiveHome", args -> {
                if (diskFull) {
                    throw new SaikuServiceException("disk full");
                }
                events.add("archive " + args[0]);
                return true;
            });

    private final UserService service = new UserService();

    @Before
    public void setUp() {
        bob.setUsername("bob");
        service.setJdbcUserDAO(new JdbcUserDAO() {
            @Override
            public SaikuUser findByUserId(int id) {
                return bob;
            }

            @Override
            public void deleteUser(SaikuUser user) {
                events.add("delete " + user.getUsername());
            }

            @Override
            public void deleteUser(String id) {
                events.add("delete " + id);
            }
        });
        DatasourceService files = repository.service();
        files.setRepositoryFileListeners(List.of(new RepositoryFileListener() {
            @Override
            public void onFileSaved(String path, String content, String writer, DatasourceService service) {}

            @Override
            public void onFileRemoved(String path, String writer, DatasourceService service) {
                events.add("removed " + path);
            }
        }));
        service.setDatasourceService(files);
        service.setiDatasourceManager(repository.manager());
    }

    @Test
    public void theHomeIsArchivedAndItsFilesCountAsDeleted() {
        service.removeUser("7");
        service.deleteUser(bob);

        assertEquals(
                List.of(
                        "archive bob",
                        "removed homes/bob/d.saikudash",
                        "delete 7",
                        "archive bob",
                        "removed homes/bob/d.saikudash",
                        "delete bob"),
                events);
    }

    @Test
    public void theAccountStaysIfTheHomeCannotBeArchived() {
        diskFull = true;
        assertThrows(SaikuServiceException.class, () -> service.removeUser("7"));
        assertThrows(SaikuServiceException.class, () -> service.deleteUser(bob));
        assertEquals(List.of(), events);
    }
}
