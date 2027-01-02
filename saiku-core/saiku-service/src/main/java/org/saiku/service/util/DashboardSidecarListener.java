/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.util;

import java.util.List;
import org.saiku.service.comments.CommentService;
import org.saiku.service.datasource.DatasourceService;
import org.saiku.service.datasource.RepositoryFileListener;
import org.saiku.service.history.DashboardHistoryService;

/**
 * Keeps comments and version history with their dashboard, whichever endpoint moves or deletes it
 * (saiku#2785). Left behind, they would pass to the next dashboard saved at the same path.
 */
public class DashboardSidecarListener implements RepositoryFileListener {

    private static final List<String> KINDS = List.of(CommentService.KIND, DashboardHistoryService.KIND);
    private static final String DASHBOARD = ".saikudash";

    @Override
    public void onFileSaved(String path, String content, String writer, DatasourceService datasourceService) {}

    @Override
    public void onFileRemoved(String path, String writer, DatasourceService datasourceService) {
        for (String kind : KINDS) {
            DashboardSidecars.purge(datasourceService, kind, path);
        }
    }

    @Override
    public void onFileMoved(String source, String target, String writer, DatasourceService datasourceService) {
        String from = RepositoryPaths.normalize(source);
        String to = RepositoryPaths.normalize(target);
        if (from.equals(to)) {
            return;
        }
        if (from.endsWith(DASHBOARD)) {
            move(datasourceService, from, to);
            return;
        }
        // A folder: every dashboard in it has moved.
        List<String> moved = RepositoryPaths.files(
                datasourceService.getFiles(List.of("saikudash"), "admin", List.of("ROLE_ADMIN"), to));
        for (String path : moved) {
            if (path.startsWith(to + "/")) {
                move(datasourceService, from + path.substring(to.length()), path);
            }
        }
    }

    private static void move(DatasourceService datasourceService, String from, String to) {
        for (String kind : KINDS) {
            DashboardSidecars.move(datasourceService, kind, from, to);
        }
    }
}
