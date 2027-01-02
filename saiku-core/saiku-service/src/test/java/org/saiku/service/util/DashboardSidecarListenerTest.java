/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Before;
import org.junit.Test;
import org.saiku.repository.IRepositoryObject;
import org.saiku.repository.RepositoryFileObject;
import org.saiku.service.comments.CommentService;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.history.DashboardHistoryService;

/** saiku#2785: comments and history follow the dashboard, whichever endpoint changes it. */
public class DashboardSidecarListenerTest {

    private static final List<String> USER = List.of("ROLE_USER");

    private final Map<String, String> internal = new HashMap<>();
    private final List<String> dashboards = new ArrayList<>();
    private final DatasourceService files = new RepositoryStub()
            // The repository answers an absent file with an empty string.
            .on("getInternalFileData", args -> internal.getOrDefault((String) args[0], ""))
            .on("saveInternalFile", args -> {
                internal.put((String) args[0], (String) args[1]);
                return "Save Okay";
            })
            .on("removeInternalFile", args -> internal.remove((String) args[0]))
            .on("getFiles", args -> listing())
            .on("removeFile", args -> "Remove Okay")
            .on("moveFile", args -> "Move Okay")
            .service();
    private final CommentService comments = new CommentService();
    private final DashboardHistoryService history = new DashboardHistoryService();

    @Before
    public void setUp() {
        files.setRepositoryFileListeners(List.of(new DashboardSidecarListener()));
        comments.setDatasourceService(files);
        history.setDatasourceService(files);
    }

    private List<IRepositoryObject> listing() {
        List<IRepositoryObject> found = new ArrayList<>();
        dashboards.forEach(p -> found.add(new RepositoryFileObject("x", "#" + p, "saikudash", "/" + p, null)));
        return found;
    }

    private void seed(String path) {
        dashboards.add(path);
        comments.add(path, "t", "alice", "for alice only");
        history.archive(path, "{\"v\":1}", "alice");
        assertSeen(path, 1);
    }

    private void assertSeen(String path, int count) {
        assertEquals(path, count, comments.list(path, "t").size());
        assertEquals(path, count, history.list(path).size());
    }

    @Test
    public void deletingThroughTheRepositoryDeletesThem() {
        seed("S/salaries.saikudash");
        files.removeFile("/S/./salaries.saikudash", "alice", USER);
        assertSeen("S/salaries.saikudash", 0);
        assertTrue(internal.toString(), internal.isEmpty());
    }

    @Test
    public void movingAFileTakesThemAlong() {
        seed("S/salaries.saikudash");
        files.moveFile("S/salaries.saikudash", "homes/alice/mine.saikudash", "alice", USER);
        assertSeen("S/salaries.saikudash", 0);
        assertSeen("homes/alice/mine.saikudash", 1);
    }

    @Test
    public void movingAFolderTakesThemAlong() {
        seed("S/sub/salaries.saikudash");
        dashboards.set(0, "T/sub/salaries.saikudash");
        files.moveFile("/S", "/T", "alice", USER);
        assertSeen("S/sub/salaries.saikudash", 0);
        assertSeen("T/sub/salaries.saikudash", 1);
    }

    @Test
    public void allSpellingsOfAPathShareOneFile() {
        seed("S/salaries.saikudash");
        comments.add("/S/x/..//salaries.saikudash", "t", "bob", "second");
        assertEquals(2, comments.list("S/./salaries.saikudash", "t").size());
        assertEquals(2, internal.size());
    }

    /** Earlier versions hashed the path as it was written. */
    @Test
    public void dataOfEarlierVersionsIsStillFoundAndRemoved() {
        String line = "{\"id\":\"1\",\"tileId\":\"t\",\"body\":\"old\",\"author\":\"alice\"}\n";
        dashboards.add("S/a.saikudash");
        internal.put("saiku-comments-v2-" + DashboardSidecars.sha256Hex("/S/a.saikudash") + ".jsonl", line);
        assertEquals(1, comments.list("S/a.saikudash", "t").size());
        files.removeFile("S/a.saikudash", "alice", USER);
        assertEquals(0, comments.list("S/a.saikudash", "t").size());

        internal.put(DashboardSidecars.legacyPath("comments", "S/a.saikudash"), line);
        assertEquals(1, comments.list("S/a.saikudash", "t").size());
        dashboards.set(0, "S/b.saikudash");
        files.moveFile("S/a.saikudash", "S/b.saikudash", "alice", USER);
        assertEquals(1, comments.list("S/b.saikudash", "t").size());
        assertEquals(0, comments.list("S/a.saikudash", "t").size());
    }
}
