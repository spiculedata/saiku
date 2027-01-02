/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.saiku.repository.IRepositoryObject;
import org.saiku.repository.RepositoryFileObject;
import org.saiku.repository.RepositoryFolderObject;

/** One spelling per repository path. */
public final class RepositoryPaths {

    private RepositoryPaths() {}

    /** Resolves {@code .}, {@code ..}, {@code \}, doubled and outer slashes, as the repository does when it opens a file. */
    public static String normalize(String path) {
        if (path == null) {
            return null;
        }
        Deque<String> segments = new ArrayDeque<>();
        for (String segment : path.replace('\\', '/').split("/")) {
            if (segment.equals("..")) {
                segments.pollLast();
            } else if (!segment.isEmpty() && !segment.equals(".")) {
                segments.addLast(segment);
            }
        }
        return String.join("/", segments);
    }

    /** The normalized paths of all files in a listing, including those in its folders. */
    public static List<String> files(List<IRepositoryObject> listing) {
        List<String> paths = new ArrayList<>();
        if (listing != null) {
            for (IRepositoryObject object : listing) {
                if (object instanceof RepositoryFolderObject folder) {
                    paths.addAll(files(folder.getRepoObjects()));
                } else if (object instanceof RepositoryFileObject file) {
                    paths.add(normalize(file.getPath()));
                }
            }
        }
        return paths;
    }
}
