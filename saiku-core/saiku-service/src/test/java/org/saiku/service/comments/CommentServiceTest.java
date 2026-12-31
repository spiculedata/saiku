/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.comments;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import org.junit.Before;
import org.junit.Test;
import org.saiku.repository.IRepositoryObject;
import org.saiku.repository.RepositoryFileObject;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.util.DashboardSidecars;
import org.saiku.service.util.Overlap;
import org.saiku.service.util.StorageLimits;

/**
 * Unit coverage for {@link CommentService} (issue #942) — append/list/soft-delete
 * mechanics, per-tile scoping, @-mention parsing, the canRead gate, and the
 * traversal-flattened storage path. Uses an in-memory {@link DatasourceService}
 * stub so no repository/filesystem is needed.
 */
public class CommentServiceTest {

    /** In-memory internal-file store; getFileData controls the canRead gate. */
    private static class FakeDs extends DatasourceService {
        final Map<String, String> internal = new HashMap<>();
        final List<String> dashboards = new ArrayList<>();
        boolean dashboardReadable = true;

        @Override
        public String saveInternalFile(String path, String content, String type) {
            internal.put(path, content);
            return "Save Okay";
        }

        @Override
        public String getInternalFileData(String path) {
            return internal.get(path);
        }

        @Override
        public String getFileData(String path, String username, List<String> roles) {
            return dashboardReadable ? "{\"id\":\"x\"}" : null;
        }

        @Override
        public void removeInternalFile(String path) {
            internal.remove(path);
        }

        @Override
        public List<IRepositoryObject> getFiles(List<String> type, String username, List<String> roles) {
            List<IRepositoryObject> files = new ArrayList<>();
            for (String path : dashboards) {
                files.add(new RepositoryFileObject("x.saikudash", "#" + path, "saikudash", "/" + path, List.of()));
            }
            return files;
        }
    }

    private FakeDs ds;
    private CommentService svc;

    private static final String DASH = "dashboards/foo.saikudash";

    /** One pre-upgrade comment row, as the legacy writer left it. */
    private static final String LEGACY_LINE = "{\"id\":\"old\",\"body\":\"pre-upgrade\",\"tile\":\"t1\","
            + "\"author\":\"admin\",\"created\":0,\"mentions\":[]}\n";

    @Before
    public void setUp() {
        ds = new FakeDs();
        ds.dashboards.add(DASH);
        svc = new CommentService();
        svc.setDatasourceService(ds);
    }

    @Test
    public void add_then_list_scoped_by_tile() {
        svc.add(DASH, "t1", "admin", "hello on tile one");
        svc.add(DASH, "t2", "bob", "different tile");
        svc.add(DASH, "t1", "admin", "second on t1");

        List<Comment> t1 = svc.list(DASH, "t1");
        assertEquals(2, t1.size());
        assertEquals("hello on tile one", t1.get(0).body);
        assertEquals("second on t1", t1.get(1).body); // insertion order preserved
        assertEquals(1, svc.list(DASH, "t2").size());
        assertEquals(0, svc.list(DASH, "tX").size());
    }

    @Test
    public void soft_delete_hides_from_list_but_keeps_order() {
        Comment a = svc.add(DASH, "t1", "admin", "first");
        svc.add(DASH, "t1", "admin", "second");
        assertTrue(svc.softDelete(DASH, a.id));

        List<Comment> live = svc.list(DASH, "t1");
        assertEquals("deleted one is hidden", 1, live.size());
        assertEquals("second", live.get(0).body);
        // The deleted row is still on disk (findById sees it) so order is kept.
        assertTrue(svc.findById(DASH, a.id).deleted);
        assertFalse("deleting unknown id is false", svc.softDelete(DASH, "nope"));
    }

    @Test
    public void purge_removes_the_comment_file() {
        svc.add(DASH, "t1", "admin", "hi");
        assertEquals(1, svc.list(DASH, "t1").size());
        ds.dashboards.remove(DASH);
        svc.purge(DASH);
        assertEquals("purged thread is empty", 0, svc.list(DASH, "t1").size());
    }

    /** saiku#2550d (review): purge must also remove the LEGACY sidecar — a deleted
     *  dashboard's pre-upgrade comments must not pass to the next dashboard that
     *  flattens to the same name, and a delete-then-recreate at the same path must
     *  not resurrect deleted comments. */
    @Test
    public void purge_removes_the_legacy_file_so_a_recreated_dashboard_starts_clean() {
        String legacy = DashboardSidecars.legacyPath(CommentService.KIND, DASH);
        ds.internal.put(legacy, LEGACY_LINE);
        ds.dashboards.remove(DASH);
        svc.purge(DASH);
        assertNull("legacy file removed with the dashboard", ds.internal.get(legacy));
        ds.dashboards.add(DASH);
        assertEquals(0, svc.list(DASH, "t1").size());
    }

    /** Deleting homes/a_b/x must remove the legacy file even though user a's
     *  homes/a/b/x flattens to the SAME name — but only once a_b/x is the sole
     *  flattened owner; while both exist the file is ambiguous and stays. */
    @Test
    public void purge_deletes_the_legacy_file_for_a_b_x_only_when_it_is_the_sole_flattened_owner() {
        String ab = "homes/a_b/x.saikudash";
        String abx = "homes/a/b/x.saikudash";
        ds.dashboards.clear();
        ds.dashboards.add(ab);
        String legacy = DashboardSidecars.legacyPath(CommentService.KIND, ab);
        ds.internal.put(legacy, LEGACY_LINE);

        // Only a_b exists: the file is unambiguous and goes with its dashboard.
        ds.dashboards.remove(ab);
        svc.purge(ab);
        assertNull("legacy file removed when no other dashboard flattens to the name", ds.internal.get(legacy));

        // User a recreates the collision path; it must read nothing.
        ds.dashboards.clear();
        ds.dashboards.add(abx);
        assertEquals(
                "a/b/x must not inherit a_b/x's pre-upgrade comments",
                0,
                svc.list(abx, "t1").size());
    }

    /** While both colliding dashboards exist, deleting ONE of them keeps the
     *  ambiguous legacy file for operator recovery. */
    @Test
    public void purge_keeps_an_ambiguous_legacy_file_when_another_dashboard_still_shares_the_flattened_name() {
        String ab = "homes/a_b/x.saikudash";
        String abx = "homes/a/b/x.saikudash";
        ds.dashboards.clear();
        ds.dashboards.add(ab);
        ds.dashboards.add(abx);
        String legacy = DashboardSidecars.legacyPath(CommentService.KIND, ab);
        ds.internal.put(legacy, LEGACY_LINE);

        ds.dashboards.remove(ab);
        svc.purge(ab);
        assertNotNull(
                "ambiguous legacy file kept while another dashboard shares the flattened name",
                ds.internal.get(legacy));
    }

    @Test
    public void mentions_are_parsed_from_body() {
        Comment c = svc.add(DASH, "t1", "admin", "ping @bob and @krishna, also @bob again");
        assertEquals(List.of("bob", "krishna"), c.mentions); // de-duped, in order
        assertEquals(List.of(), CommentService.parseMentions("no mentions here"));
        assertEquals(List.of("a.b-c_d"), CommentService.parseMentions("hi @a.b-c_d!"));
    }

    @Test
    public void missing_file_is_empty_thread() {
        assertEquals(0, svc.list("dashboards/never.saikudash", "t1").size());
        assertNull(svc.findById("dashboards/never.saikudash", "anything"));
    }

    @Test
    public void canRead_gate() {
        ds.dashboardReadable = true;
        assertTrue(svc.canReadDashboard(DASH, "admin", List.of("ROLE_ADMIN")));
        ds.dashboardReadable = false;
        assertFalse(svc.canReadDashboard(DASH, "bob", List.of("ROLE_USER")));
        // Non-dashboard paths are rejected outright.
        assertFalse(svc.canReadDashboard("dashboards/foo.saiku", "admin", List.of("ROLE_ADMIN")));
        assertFalse(svc.canReadDashboard(null, "admin", List.of("ROLE_ADMIN")));
    }

    @Test
    public void comments_path_is_hashed_namespaced_and_flat() {
        // saiku#2550d: the file key is a hash of the EXACT path, so two different
        // paths can no longer collapse onto one file the way the old sanitised
        // flattening let homes/a_b/x and homes/a/b/x do. Still a single flat name
        // at the datadir root, with no separators or parent-dir hops anywhere in it.
        String flat = CommentService.commentsPath("dashboards/foo.saikudash");
        assertTrue(flat.startsWith("saiku-comments-v2-"));
        assertTrue(flat.endsWith(".jsonl"));
        assertFalse("no separators survive", flat.contains("/") || flat.contains("\\"));
        String evil = CommentService.commentsPath("../../etc/passwd");
        assertTrue(evil.startsWith("saiku-comments-v2-"));
        assertFalse("no parent-dir hops survive", evil.contains(".."));
        assertFalse("no separators survive", evil.contains("/") || evil.contains("\\"));
        // Paths differing only by / versus _ map to DIFFERENT files.
        assertNotEquals(
                CommentService.commentsPath("homes/a_b/x.saikudash"),
                CommentService.commentsPath("homes/a/b/x.saikudash"));
    }

    @Test
    public void unambiguous_legacy_sidecar_is_found_and_preserved_on_write() {
        // saiku#2550d: reads fall back to the pre-#2550 sanitised name, so a
        // dashboard with existing comments keeps them after upgrade.
        String legacy = "saiku-comments-" + DASH.replaceAll("[^A-Za-z0-9._-]", "_") + ".jsonl";
        ds.internal.put(legacy, "{\"tileId\":\"t1\",\"author\":\"admin\",\"body\":\"legacy\"}\n");
        assertEquals(1, svc.list(DASH, "t1").size());
        assertEquals("legacy", svc.list(DASH, "t1").get(0).body);

        // The v2 copy takes precedence while the legacy file remains for recovery.
        svc.add(DASH, "t1", "admin", "new");
        assertTrue(ds.internal.containsKey(legacy));
        List<Comment> after = svc.list(DASH, "t1");
        assertEquals(2, after.size());
        assertEquals("legacy", after.get(0).body);
        assertEquals("new", after.get(1).body);
    }

    @Test
    public void colliding_legacy_comments_are_not_read_or_stolen_by_either_dashboard() {
        String owner = "homes/a_b/x.saikudash";
        String other = "homes/a/b/x.saikudash";
        ds.dashboards.clear();
        ds.dashboards.add(owner);
        ds.dashboards.add(other);
        String legacy = "saiku-comments-" + owner.replaceAll("[^A-Za-z0-9._-]", "_") + ".jsonl";
        String original = "{\"tileId\":\"t1\",\"author\":\"owner\",\"body\":\"private\"}\n";
        ds.internal.put(legacy, original);

        assertTrue(svc.list(owner, "t1").isEmpty());
        assertTrue(svc.list(other, "t1").isEmpty());
        svc.add(other, "t1", "bob", "new");
        assertEquals("new", svc.list(other, "t1").get(0).body);
        assertTrue(svc.list(owner, "t1").isEmpty());
        assertEquals(original, ds.internal.get(legacy));
    }

    // ----------------------- #2535 storage caps -----------------------

    @Test
    public void oversized_body_is_refused() {
        System.setProperty(StorageLimits.KEY_COMMENT_BODY_BYTES, "1024"); // the clamp floor
        try {
            CommentLimitExceededException e = assertThrows(
                    CommentLimitExceededException.class, () -> svc.add(DASH, "t1", "admin", "x".repeat(2048)));
            assertEquals(CommentLimitExceededException.Kind.BODY_TOO_LARGE, e.getKind());
            assertTrue(e.getMessage().contains("saiku.comments.maxBodyBytes"));
            // Nothing was written.
            assertEquals(0, svc.list(DASH, "t1").size());
        } finally {
            System.clearProperty(StorageLimits.KEY_COMMENT_BODY_BYTES);
        }
    }

    @Test
    public void count_cap_refuses_and_deleted_comments_do_not_count() {
        System.setProperty(StorageLimits.KEY_COMMENT_MAX_COUNT, "10"); // the clamp floor
        try {
            for (int i = 0; i < 10; i++) {
                svc.add(DASH, "t1", "admin", "c" + i);
            }
            CommentLimitExceededException e = assertThrows(
                    CommentLimitExceededException.class, () -> svc.add(DASH, "t1", "admin", "one too many"));
            assertEquals(CommentLimitExceededException.Kind.COUNT_REACHED, e.getKind());
            assertTrue(e.getMessage().contains("saiku.comments.maxCount"));

            // A soft-deleted comment no longer counts towards the cap.
            assertTrue(svc.softDelete(DASH, svc.list(DASH, "t1").get(0).id));
            Comment c = svc.add(DASH, "t1", "admin", "fits again");
            assertNotNull(c);
            assertEquals(10, svc.list(DASH, "t1").size());
        } finally {
            System.clearProperty(StorageLimits.KEY_COMMENT_MAX_COUNT);
        }
    }

    /** saiku#2749: a slow store makes an unguarded read-change-write lose comments every time. */
    @Test
    public void comments_added_and_deleted_at_once_are_all_kept() throws Exception {
        Map<String, String> store = new java.util.concurrent.ConcurrentHashMap<>();
        svc.setDatasourceService(new DatasourceService() {
            @Override
            public String saveInternalFile(String path, String content, String type) {
                store.put(path, content);
                return "Save Okay";
            }

            @Override
            public String getInternalFileData(String path) {
                String read = store.getOrDefault(path, "");
                pause();
                return read;
            }
        });
        Comment doomed = svc.add(DASH, "t1", "admin", "doomed");
        List<Callable<?>> tasks = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            String body = "comment " + i;
            tasks.add(() -> svc.add(DASH, "t1", "admin", body));
        }
        tasks.add(() -> svc.softDelete(DASH, doomed.id));
        Overlap.run(tasks);
        assertEquals(8, svc.list(DASH, "t1").size());
    }

    private static void pause() {
        try {
            Thread.sleep(5);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
