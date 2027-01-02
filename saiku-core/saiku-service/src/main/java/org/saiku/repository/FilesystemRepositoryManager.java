/*
 *   Copyright 2012 OSBI Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */
package org.saiku.repository;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpSession;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.JAXBException;
import jakarta.xml.bind.Marshaller;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang3.StringUtils;
import org.saiku.database.dto.MondrianSchema;
import org.saiku.datasources.connection.RepositoryFile;
import org.saiku.datasources.connection.encrypt.CryptoUtil;
import org.saiku.service.user.UserService;
import org.saiku.service.util.exception.SaikuServiceException;
import org.saiku.service.util.security.Usernames;
import org.saiku.service.util.xml.SecureXml;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Classpath Repository Manager for Saiku.
 */
public class FilesystemRepositoryManager implements IRepositoryManager {
    private static final String ORBIS_WORKSPACE_DIR = "workspace";
    private static final Logger log = LoggerFactory.getLogger(FilesystemRepositoryManager.class);

    /**
     * saiku#2525: the reserved filename of the ACL sidecar that {@link Acl2} persists inside the
     * folder it protects, keyed by absolute path. The sidecar is infrastructure, not repository
     * content: nothing may read, write, delete, move or list it through any content door (the
     * repository resource, dashboards, apps, notebooks, history, embed-authoring, zip-upload),
     * because an ordinary write to it is a takeover of the folder's ACL and an ordinary read of
     * it discloses the server's absolute saiku-home path, every grantee and the names of private
     * files. ACLs change only through {@link #setACL}/{@link #getACL} (which need GRANT).
     */
    private static final String ACL_SIDECAR_FILENAME = "acl.json";

    /** saiku#2525: the Jackson type of a sidecar's key→entry map, shared by the sidecar re-key helpers. */
    private static final TypeReference<Map<String, AclEntry>> ACL_MAP_TYPE =
            new TypeReference<Map<String, AclEntry>>() {};

    /**
     * Opt back in to the legacy {@code <workspace>_<name>} decoration on loaded datasource names
     * (saiku#1871). Off by default: in single-tenant OSS the workspace directory is always the
     * default {@code unknown}, so the prefix only ever added noise.
     *
     * <p>Read per call rather than cached so a test — or an operator debugging a migration — can
     * flip it without a restart. This runs once per datasource per load, not per request.
     */
    public static final String WORKSPACE_PREFIX_PROPERTY = "saiku.datasources.workspacePrefix";

    static boolean isWorkspacePrefixEnabled() {
        return Boolean.parseBoolean(System.getProperty(WORKSPACE_PREFIX_PROPERTY, "false"));
    }

    private static FilesystemRepositoryManager ref;
    private final String defaultRole;
    private final boolean workspaces;
    private UserService userService;
    private String append;
    private String session = null;
    private boolean bootstrapping;

    private String sep = "/";
    private ScopedRepo sessionRegistry;

    private FilesystemRepositoryManager(
            String data, String defaultRole, ScopedRepo sessionRegistry, boolean workspaces) {

        log.info("Path is " + data);
        this.append = cleanse(data);
        log.info("Path is now" + data);
        this.defaultRole = defaultRole;
        this.sessionRegistry = sessionRegistry;
        this.workspaces = workspaces;
    }

    public static synchronized FilesystemRepositoryManager getFilesystemRepositoryManager(
            String data, String defaultRole, ScopedRepo sessionRegistry, boolean workspaces) {
        if (ref == null)
            // it's ok, we can call this constructor
            ref = new FilesystemRepositoryManager(data, defaultRole, sessionRegistry, workspaces);
        return ref;
    }

    public Object clone() throws CloneNotSupportedException {
        throw new CloneNotSupportedException();
        // that'll teach 'em
    }

    public void init() {}

    public boolean start(UserService userService) throws RepositoryException {
        this.userService = userService;

        if (session == null) {
            File f = new File(this.append, "unknown");
            if (!f.exists()) {
                f.mkdir();
            }

            seedSkeleton();

            log.info("node added");
            this.session = "init";
        } else {
            seedSkeleton();
        }

        return true;
    }

    /**
     * Seed the standard repository skeleton with sensible default ACLs.
     *
     * <p>Idempotent — re-running {@code start()} (e.g. on workspace bootstrap)
     * re-applies these grants but does not destroy user content. Owner of every
     * seeded ACL is {@code admin}.
     *
     * <ul>
     *   <li><b>/homes/</b> — SECURED, defaultRole READ. Per-user PRIVATE folders
     *       are added on first login via {@link #createUser(String)}.</li>
     *   <li><b>/datasources/</b> — SECURED, ROLE_ADMIN WRITE/READ/GRANT, nothing for anyone
     *       else. saiku#1904: this was PUBLIC, and PUBLIC resolved to WRITE for every
     *       authenticated user, so any account could drop a datasource descriptor here
     *       (the write half of the saiku#1902/#1903 RCE chain). Descriptors carry warehouse
     *       credentials and are consumed server-side, so non-admins have no reason to see
     *       them either.</li>
     *   <li><b>/dashboards/</b> — SECURED, ROLE_ADMIN WRITE/READ/GRANT. User-saved
     *       dashboards live under {@code /homes/<user>/} where the home ACL applies;
     *       the top-level folder is admin-only-write to prevent cross-user clobber
     *       (closes saiku#948).</li>
     *   <li><b>/queries/</b> — SECURED, ROLE_ADMIN WRITE/READ/GRANT. Same rationale
     *       as {@code /dashboards/}.</li>
     *   <li><b>/legacyreports/</b> — PUBLIC, ROLE_ADMIN WRITE/READ/GRANT. Mirrors
     *       historical behaviour; since saiku#1904 PUBLIC grants READ, not WRITE, to
     *       non-admins.</li>
     * </ul>
     *
     * <p>Historical bug fixed inline: prior code captured one {@code File n} for
     * {@code /homes/} and then re-serialised every subsequent folder's ACL onto
     * that same reference — so the supposed {@code /datasources/} and
     * {@code /legacyreports/} ACLs were silently overwriting {@code /homes/}'s
     * {@code acl.json}. Each {@link #seedAcl} call now operates on its own folder.
     */
    private void seedSkeleton() throws RepositoryException {
        // saiku#2786: before the seeds, which add the current key for /homes.
        Acl2.rekeyMovedRepository(getNode(sep));
        seedAcl(this.createFolder(sep + "homes"), homesGrant());
        // saiku#1904: admin-only. Re-applied on every start(), so an established home is
        // tightened on its next boot without a migration step.
        seedAcl(this.createFolder(sep + "datasources"), securedAdminGrant());
        seedAcl(this.createFolder(sep + "dashboards"), securedAdminGrant());
        seedAcl(this.createFolder(sep + "queries"), securedAdminGrant());
        seedAcl(this.createFolder(sep + "legacyreports"), publicAdminGrant());
    }

    /** Write an {@link AclEntry} to {@code folder/acl.json}. */
    private void seedAcl(File folder, AclEntry entry) {
        synchronized (Acl2.SIDECAR_LOCK) {
            Acl2 acl2 = new Acl2(folder);
            acl2.addEntry(folder.getPath(), entry);
            acl2.serialize(folder);
        }
    }

    /** {@code defaultRole} → READ; SECURED; admin owner. The {@code /homes/} default. */
    private AclEntry homesGrant() {
        HashMap<String, List<AclMethod>> roles = new HashMap<>();
        ArrayList<AclMethod> grants = new ArrayList<>();
        grants.add(AclMethod.READ);
        roles.put(defaultRole, grants);
        return new AclEntry("admin", AclType.SECURED, roles, null);
    }

    /** {@code ROLE_ADMIN} → WRITE/READ/GRANT; PUBLIC; admin owner. */
    private AclEntry publicAdminGrant() {
        return new AclEntry("admin", AclType.PUBLIC, adminGrants(), null);
    }

    /** {@code ROLE_ADMIN} → WRITE/READ/GRANT; SECURED; admin owner. */
    private AclEntry securedAdminGrant() {
        return new AclEntry("admin", AclType.SECURED, adminGrants(), null);
    }

    private Map<String, List<AclMethod>> adminGrants() {
        HashMap<String, List<AclMethod>> roles = new HashMap<>();
        ArrayList<AclMethod> grants = new ArrayList<>();
        grants.add(AclMethod.WRITE);
        grants.add(AclMethod.READ);
        grants.add(AclMethod.GRANT);
        roles.put("ROLE_ADMIN", grants);
        return roles;
    }

    public void createUser(String u) throws RepositoryException {
        // saiku#1907: the username is concatenated into "/homes/" + u to build the
        // home path. The #1906 createFolder guard rejects a path that ESCAPES the
        // datadir, but a ".." (or a separator) that stays INSIDE it — e.g.
        // "../datasources" or "a/b" — resolves to another folder within the repo,
        // letting createUser rewrite that folder's acl.json and plant the caller as
        // its PRIVATE owner. Require the username to be a single safe path segment
        // before it is ever used to build a path. Fail closed.
        validateUsernameSegment(u);

        // saiku#1907 F4: reuse (and rename to canonical) an existing case-variant home instead of
        // creating a divergent duplicate, so a pre-existing mixed-case home (/homes/Admin) becomes
        // the user's single canonical home (/homes/admin) and its content stays reachable.
        File homesDir = this.createFolder(sep + "homes");
        File node = resolveHomeFolder(homesDir, u);

        // saiku#1907 N2: the resolved home's REAL on-disk (canonical) name must match the identity.
        // Defeats Win32 8.3 short-name / trailing-dot / ADS aliasing (and symlink aliasing) onto an
        // entry-less namesake home — e.g. createUser("BOBBYV~1") resolving onto /homes/bobbyvonsmith
        // and stamping owner="BOBBYV~1" (takeover). Entry-less homes are common in a moved/restored
        // datadir. Fail closed.
        if (!homeNameMatches(node, u)) {
            throw new SaikuServiceException("Home folder name does not match the resolved identity");
        }

        synchronized (Acl2.SIDECAR_LOCK) {
            // saiku#1907 F5: the folder NAME is the ownership authority (ownsHome already treats it so).
            Acl2 acl2 = new Acl2(node);
            AclEntry existing = acl2.getEntry(node.getPath());
            if (existing != null && Usernames.sameUser(existing.getOwner(), u)) {
                return; // owner already correct — non-clobbering (preserves user-set shares on the home).
            }
            if (existing != null) {
                // A foreign/stale owner (planted state, or a stale absolute key surfaced by a rename):
                // RESTORE ownership to the namesake and self-heal. The previous throw was silently
                // swallowed by SessionResource and made planted bad state permanent, while protecting
                // nothing (two distinct case-variant external accounts still canonicalise to one
                // identity). Log WARN so operators see it.
                log.warn(
                        "Restoring ownership of home '{}' to '{}' (was '{}') — saiku#1907 F5",
                        node.getName(),
                        u,
                        existing.getOwner());
            }
            acl2.addEntry(node.getPath(), new AclEntry(u, AclType.PRIVATE, null, null));
            acl2.serialize(node);
        }
    }

    /**
     * Resolve the home folder for {@code u}: the exact {@code /homes/<u>} when it exists, else a
     * case-variant sibling ({@code /homes/Admin} for {@code admin}) RENAMED to the canonical name
     * so {@code /homes/<canonical>} is authoritative for the UI (saiku#1907 F4), else a freshly
     * created {@code /homes/<u>}.
     */
    private File resolveHomeFolder(File homesDir, String u) {
        File exact = new File(homesDir, u);
        if (exact.isDirectory()) {
            return exact;
        }
        File variant = findCaseVariantHome(homesDir, u);
        if (variant == null) {
            return this.createFolder(sep + "homes" + sep + u); // fresh home
        }
        log.info("Reusing case-variant home '{}' for identity '{}' (saiku#1907 F4)", variant.getName(), u);
        return renameHomeToCanonical(variant, new File(homesDir, u));
    }

    /**
     * The single {@code /homes} subfolder whose name is a case-variant of {@code u} (not the exact
     * name), or null. Deterministic when several exist: sorted by name, first wins, WARN logged
     * (saiku#1907 N4).
     */
    private static File findCaseVariantHome(File homesDir, String u) {
        File[] children = homesDir.listFiles();
        if (children == null) {
            return null;
        }
        List<File> variants = new ArrayList<>();
        for (File c : children) {
            if (c.isDirectory() && !c.getName().equals(u) && Usernames.sameUser(c.getName(), u)) {
                variants.add(c);
            }
        }
        if (variants.isEmpty()) {
            return null;
        }
        variants.sort(java.util.Comparator.comparing(File::getName));
        if (variants.size() > 1) {
            log.warn(
                    "Multiple case-variant homes for '{}': {} — using '{}'",
                    u,
                    variants,
                    variants.get(0).getName());
        }
        return variants.get(0);
    }

    /**
     * saiku#1907 F4: rename a case-variant home to its canonical name so {@code /homes/<canonical>}
     * is authoritative (the UI addresses a home by the canonical identity, so a left-behind
     * {@code /homes/Admin} made {@code getAllFiles("/homes/admin")} null and the next save recreate a
     * duplicate). Guarded and best-effort — on any failure the variant is used in place. On success
     * the stale absolute-path ACL keys inside are re-keyed to the new path; {@code createUser} then
     * re-stamps the folder's own entry.
     */
    private File renameHomeToCanonical(File variant, File canonical) {
        try {
            if (canonical.exists()) {
                return variant; // canonical already present (race / case-insensitive FS) — use in place
            }
            String oldPrefix = canonicalPathString(variant);
            if (variant.renameTo(canonical)) {
                log.warn(
                        "Renamed case-variant home '{}' to canonical '{}' (saiku#1907 F4)",
                        variant.getName(),
                        canonical.getName());
                Acl2.rekeyAclPaths(canonical, oldPrefix, canonicalPathString(canonical));
                return canonical;
            }
            log.warn(
                    "Could not rename case-variant home '{}' to '{}'; using it in place",
                    variant.getName(),
                    canonical.getName());
        } catch (Exception e) {
            log.warn("Home rename failed for '{}'; using it in place", variant.getName(), e);
        }
        return variant;
    }

    /** saiku#1907 N2: does the home's REAL on-disk (canonical) leaf name match the identity {@code u}? */
    private static boolean homeNameMatches(File node, String u) {
        try {
            return Usernames.sameUser(node.getCanonicalFile().getName(), u);
        } catch (Exception e) {
            return Usernames.sameUser(node.getName(), u);
        }
    }

    /**
     * saiku#1907: validate that {@code u} is a single safe path segment usable as a
     * home-folder name — no separators ({@code /} or {@code \}), no {@code ..}
     * traversal, no leading dot ({@code .} / {@code ..} / hidden segments), and no
     * control characters. Rejects fail-closed with a {@link SaikuServiceException}.
     * This is the choke point every login / admin add-user path funnels through
     * ({@link org.saiku.service.user.UserService#addUser} and the {@code checkFolders}
     * first-login home creation both reach {@code createUser}).
     */
    private static void validateUsernameSegment(String u) {
        if (u == null || u.trim().isEmpty()) {
            throw new SaikuServiceException("Invalid username for home folder");
        }
        // saiku#1907 F1: Win32 silently strips trailing dots/spaces and treats ':' as a
        // drive/ADS separator, so a username that normalises to a DIFFERENT on-disk name is
        // a traversal in disguise — e.g. "alice." lands on disk as "alice" and would let
        // createUser rewrite alice's acl.json (home takeover + owner lockout). Reject any
        // username whose Win32-normalised form differs from itself.
        if (!stripWindowsFilenameTail(u).equals(u)) {
            throw new SaikuServiceException("Invalid username for home folder");
        }
        if (u.indexOf('/') >= 0
                || u.indexOf('\\') >= 0
                || u.indexOf(':') >= 0
                || u.contains("..")
                || u.charAt(0) == '.'
                // saiku#1907 N4: reject a leading space (Win32 keeps it, but it aliases visually
                // and is never a legitimate account name); trailing space is caught above.
                || Character.isWhitespace(u.charAt(0))) {
            throw new SaikuServiceException("Invalid username for home folder");
        }
        // Reject the "home:" folder-name convention as a raw username (it is added by the
        // repository layer, never a legitimate account name).
        if (u.toLowerCase(java.util.Locale.ROOT).startsWith("home:")) {
            throw new SaikuServiceException("Invalid username for home folder");
        }
        for (int i = 0; i < u.length(); i++) {
            char c = u.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                throw new SaikuServiceException("Invalid username for home folder");
            }
        }
    }

    public Object getHomeFolders() throws RepositoryException {

        return this.getAllFoldersInCurrentDirectory(sep + "homes");
    }

    public Object getHomeFolder(String path) throws RepositoryException {
        return this.getAllFoldersInCurrentDirectory("home:" + path);
    }

    public Object getFolder(String user, String directory) throws RepositoryException {
        return this.getAllFoldersInCurrentDirectory(sep + "homes" + sep + "home:" + user + sep + directory);
    }

    private Object getFolderNode(String directory) throws RepositoryException {
        if (directory.startsWith(sep)) {
            directory = directory.substring(1, directory.length());
        }
        return this.getAllFoldersInCurrentDirectory(directory);
    }

    public void shutdown() {}

    public boolean createFolder(String username, String folder) throws RepositoryException {
        this.createFolder(folder);

        return true;
    }

    public boolean deleteFolder(String folder) throws RepositoryException {
        // saiku#2525: a folder named acl.json is the sidecar (any case/spelling), not content.
        refuseAclSidecarPath(folder);
        if (folder.startsWith(sep)) {
            folder = folder.substring(1, folder.length());
        }

        this.delete(folder);
        return true;
    }

    /** Hidden, so that listings leave it out; nothing under {@code /etc} has an ACL entry, so only admins can read it. */
    private static final String DELETED_HOMES = "/etc/.deleted-homes";

    @Override
    public boolean archiveHome(String username) throws RepositoryException {
        try {
            validateUsernameSegment(username);
        } catch (SaikuServiceException e) {
            return false; // createUser refuses the same name, so there is no such home.
        }
        File homes = getNode(sep + "homes");
        File home = new File(homes, username);
        if (!home.isDirectory()) {
            home = findCaseVariantHome(homes, username);
        }
        if (home == null || !homeNameMatches(home, username)) {
            return false;
        }
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS"));
        File archived = new File(createFolder(DELETED_HOMES), home.getName() + "-" + stamp);
        synchronized (Acl2.SIDECAR_LOCK) {
            try {
                Files.move(home.toPath(), archived.toPath());
            } catch (IOException e) {
                throw new RepositoryException("Could not archive a home folder", e);
            }
            // Its entries name the old owner, and a new account could have that name.
            deleteAclSidecars(archived);
        }
        log.info("Archived the home folder of a deleted user as {}", archived.getName());
        return true;
    }

    private static void deleteAclSidecars(File dir) {
        new File(dir, ACL_SIDECAR_FILENAME).delete();
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child.isDirectory() && !Files.isSymbolicLink(child.toPath())) {
                    deleteAclSidecars(child);
                }
            }
        }
    }

    public void deleteRepository() throws RepositoryException {}

    public boolean moveFolder(String user, String folder, String source, String target) throws RepositoryException {
        return false;
    }

    /**
     * saiku#1903: is {@code path} a datasource descriptor ({@code *.sds}, any case) or anything
     * under the {@code /datasources} tree? Both are consumed by the datasource loader, which lists
     * {@code *.sds} recursively across the whole datadir — so a descriptor written into a user's
     * own home is loaded (and its JDBC URL connected) exactly like one in {@code /datasources}.
     *
     * <p>The check is made against the name the file would actually have <em>on disk</em>: Win32
     * silently strips trailing dots and spaces and treats an NTFS alternate-data-stream suffix as
     * the base file, so {@code evil.sds.}, {@code "evil.sds "} and {@code evil.sds::$DATA} all land
     * as {@code evil.sds} and would otherwise slip past a naive {@code endsWith(".sds")}.
     */
    static boolean isDatasourceDescriptorPath(String path) {
        if (path == null) {
            return false;
        }
        String p = path.replace('\\', '/').trim().toLowerCase(java.util.Locale.ROOT);
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        // saiku#2521: collapse trailing separators and dot segments before the name checks —
        // "x.sds/", "x.sds/." and "x.sds//" all resolve to the single file "x.sds" on disk (the
        // same collapse Paths.get(...).normalize() performs for the manager's own resolved-path
        // guard), so a trailing "/" or "/." can no longer hide the extension from this check.
        boolean collapsed;
        do {
            collapsed = false;
            while (p.endsWith("/")) {
                p = p.substring(0, p.length() - 1);
                collapsed = true;
            }
            if (p.endsWith("/.")) {
                p = p.substring(0, p.length() - 2);
                collapsed = true;
            }
        } while (collapsed);
        p = stripWindowsFilenameTail(p);
        if (p.endsWith(".sds")) {
            return true;
        }
        String noLead = p.startsWith("/") ? p.substring(1) : p;
        return noLead.equals("datasources") || noLead.startsWith("datasources/") || p.contains("/datasources/");
    }

    /**
     * Normalise a repository path to the name Win32 would actually create on disk: drop an NTFS
     * alternate-data-stream suffix on the final segment (everything from the first {@code :} after
     * the last {@code /} — repository paths are relative, so there is no drive-letter colon), then
     * strip trailing dots and spaces. Shared by both saiku#1903 descriptor guards.
     */
    static String stripWindowsFilenameTail(String p) {
        int lastSlash = p.lastIndexOf('/');
        int colon = p.indexOf(':', lastSlash + 1);
        if (colon >= 0) {
            p = p.substring(0, colon);
        }
        int end = p.length();
        while (end > 0 && (p.charAt(end - 1) == '.' || p.charAt(end - 1) == ' ')) {
            end--;
        }
        return p.substring(0, end);
    }

    /**
     * Refuse a descriptor write unless {@code roles} carries an admin role. Enforced here — the
     * layer every REST save/move funnels through — rather than only at the resource, so a new
     * caller can't reopen the write half of the saiku#1902 chain by accident. Admin-side writes
     * ({@code saveDataSource}, internal files) don't pass through here and are unaffected.
     */
    /**
     * saiku#2525: is {@code path} the reserved ACL sidecar ({@code acl.json})? Judged on the final
     * segment of the repository path — case-insensitive, after normalising separators, empty,
     * {@code .} and {@code ..} segments and the Windows filename tail (alternate-data-stream
     * suffix, trailing dots/spaces) — so {@code /a/b/ACL.json}, {@code /a/b/acl.json/.} and
     * {@code /a/b/acl.json::$DATA} all count. This path form is public so the REST resource can
     * answer the contracted 403 before the service layer is reached; it is lexical only. The hard
     * stop is {@link #refuseAclSidecarPath}, which also judges the file the path resolves to.
     */
    public static boolean isAclSidecarPath(String path) {
        if (path == null) {
            return false;
        }
        Deque<String> segments = new ArrayDeque<>();
        for (String segment : path.replace('\\', '/').trim().split("/")) {
            if (segment.isEmpty() || segment.equals(".")) {
                continue;
            }
            if (segment.equals("..")) {
                segments.pollLast();
            } else {
                segments.addLast(segment);
            }
        }
        return !segments.isEmpty()
                && ACL_SIDECAR_FILENAME.equalsIgnoreCase(stripWindowsFilenameTail(segments.getLast()));
    }

    /** saiku#2525: is {@code f} the reserved ACL sidecar, judged on its resolved name? */
    private static boolean isAclSidecarFile(File f) {
        return f != null && ACL_SIDECAR_FILENAME.equalsIgnoreCase(stripWindowsFilenameTail(f.getName()));
    }

    /**
     * saiku#2525: refuse every direct read/write/delete of the sidecar. Enforced here — the layer
     * every content door funnels through — so a new caller cannot reopen the hole by accident, the
     * same placement as the saiku#1903 descriptor guard. The message is deliberately constant:
     * it reaches REST error bodies and log lines, and the caller path is attacker input.
     */
    private void refuseAclSidecarPath(String path) {
        if (isAclSidecarPath(path) || resolvesToAclSidecar(path)) {
            log.warn("Refused direct access to the reserved ACL sidecar (saiku#2525)");
            throw new SaikuServiceException(
                    "acl.json is a reserved ACL sidecar: it cannot be read, written or deleted as repository"
                            + " content; use the ACL API instead");
        }
    }

    /**
     * Does {@code path} land on a sidecar once resolved the way the operation itself resolves it?
     * Besides the resolved name, compares file identity with the folder's real sidecar, so a name
     * the filesystem merely aliases to it (a Windows 8.3 short name) counts. A path that does not
     * resolve is not judged here: the operation resolves it again and rejects it itself.
     */
    private boolean resolvesToAclSidecar(String path) {
        if (path == null) {
            return false;
        }
        File resolved;
        try {
            resolved = resolveWithinDatadir(fixPath(path)).toFile();
        } catch (RepositoryException | InvalidPathException e) {
            return false;
        }
        if (isAclSidecarFile(resolved)) {
            return true;
        }
        File sidecar = new File(resolved.getParentFile(), ACL_SIDECAR_FILENAME);
        if (!resolved.isFile() || !sidecar.exists()) {
            return false;
        }
        try {
            return Files.isSameFile(resolved.toPath(), sidecar.toPath());
        } catch (IOException e) {
            log.debug("Could not compare a path with its folder's sidecar", e);
            return true;
        }
    }

    private void requireAdminForDatasourceDescriptor(String path, List<String> roles) {
        if (path == null) {
            return;
        }
        // saiku#2521: decide on the RESOLVED file name, not the raw request path. The write and the
        // move land at resolveWithinDatadir()'s location — Paths.get(...).normalize() collapses
        // "homes/<u>/x.sds/", "homes/<u>/x.sds/." and "homes/<u>/x.sds//" to the single file
        // "x.sds" — so only a check made on that resolved name can match what actually lands on
        // disk. A raw-path check let a trailing separator slip past it while the write still
        // created the descriptor. Resolution failure (traversal, illegal characters) is refused
        // fail-closed, like every other caller of resolveWithinDatadir.
        String resolved;
        try {
            resolved = resolveWithinDatadir(path).toString();
        } catch (RepositoryException | InvalidPathException e) {
            log.debug("Rejecting path: {}", path);
            throw new SaikuServiceException("Path traversal attempt rejected", e);
        }
        if (!isDatasourceDescriptorPath(resolved)) {
            return;
        }
        List<String> adminRoles = userService != null ? userService.getAdminRoles() : null;
        if (adminRoles == null || adminRoles.isEmpty()) {
            adminRoles = java.util.Collections.singletonList("ROLE_ADMIN");
        }
        if (roles != null && !java.util.Collections.disjoint(roles, adminRoles)) {
            return;
        }
        log.warn("Refused non-admin write of a datasource descriptor (saiku#1903): {}", path);
        throw new SaikuServiceException(
                "Datasource descriptors (.sds) and the /datasources tree can only be modified by an administrator");
    }

    /**
     * The folder whose ACL decides about a new {@code target}: the parent of the RESOLVED file. Taken
     * from the text of the path instead, {@code homes/bob/..\\alice\\x} names bob's home on Windows and
     * writes to alice's (saiku#2784). The repository root counts as its own parent.
     */
    private File aclParent(File target) throws RepositoryException {
        File root = getNode(sep);
        return target.equals(root) ? root : target.getParentFile();
    }

    public Object saveFile(Object file, String path, String user, String type, List<String> roles)
            throws RepositoryException {
        // saiku#2525: the sidecar is reserved. An ordinary save onto acl.json is an ACL takeover.
        refuseAclSidecarPath(path);
        if (file == null) {
            // Create new folder. saiku#895 fix: the canWrite check below was
            // previously INVERTED (`if (canWrite) throw`), denying writes to
            // any user who actually had permission and permitting everyone
            // else. saiku#1906 SEC review corrected the record here: this branch
            // is NOT dead code (an earlier comment claimed no caller reaches it
            // with file == null) — it's reachable with a caller-controlled `path`,
            // and the createFolder() call below now guards against a `../`
            // segment in `path` escaping the datadir.
            File node = aclParent(getNode(path));
            Acl2 acl2 = new Acl2(node);
            acl2.setAdminRoles(userService.getAdminRoles());
            acl2.setHomesRoot(homesRoot());
            if (!acl2.canWrite(node, user, roles)) {
                throw new SaikuServiceException("You don't have permission to write to " + path);
            }

            // saiku#1936: this used to build `"./" + lastSegment` and hand THAT to
            // createFolder(), so a folder create for "/a/b/c" landed at the datadir ROOT
            // as "./c" instead of under "/a/b". createFolder() resolves through the same
            // resolveWithinDatadir()-anchored path the ACL gate above just checked, so pass
            // the caller's path through unchanged and let it resolve to its real location.
            this.createFolder(path);
            return null;

        } else {
            // saiku#895: gate the actual file write on canWrite for the
            // parent folder. The pre-fix code constructed the Acl2 but
            // never consulted it, letting any authenticated user overwrite
            // any path in the repository (including other users' homes
            // and the shared /datasources tree).
            // saiku#1903: datasource descriptors are admin-only, wherever they land. The
            // loader lists *.sds recursively across the whole datadir, so a descriptor in a
            // user's own (writable) home is picked up exactly like one in /datasources.
            requireAdminForDatasourceDescriptor(path, roles);
            File target = getNode(path);
            File parent = aclParent(target);
            // saiku#895: gate the write on canWrite. #940: when OVERWRITING an
            // existing file, check that file's own ACL (which inherits the
            // parent folder when it has no per-file entry) so a per-dashboard
            // edit/PRIVATE setting is honoured; for a NEW file, fall back to
            // the parent folder (you need folder-write to create a child).
            // saiku#1907: remember whether this is a brand-new file BEFORE we write it,
            // so we only stamp a per-file PRIVATE ACL on creation and never clobber an
            // existing per-file entry (e.g. a SECURED share the owner set on it).
            boolean isNewFile = !target.exists();
            File aclNode = target.exists() ? target : parent;
            Acl2 acl2 = new Acl2(aclNode);
            acl2.setAdminRoles(userService.getAdminRoles());
            acl2.setHomesRoot(homesRoot());
            if (!acl2.canWrite(aclNode, user, roles)) {
                throw new SaikuServiceException("You don't have permission to write to " + path);
            }

            // saiku#1936: resolve the target itself; an earlier cleanup step resolved to the datadir
            // ROOT and deleted an unrelated file there. saiku#2748: the write replaces the file in
            // one step, so a concurrent reader never sees it empty and a failure keeps the old content.
            File resNode = this.createNode(path);

            try {
                if (resNode.getParentFile() != null && !resNode.getParentFile().exists()) {
                    resNode.getParentFile().mkdirs();
                }
                AtomicFiles.write(resNode.toPath(), (String) file);
            } catch (IOException e) {
                log.error("Failed to write file to {}", path, e);
            }

            // saiku#1907: give every newly-created file under a user's home its own
            // PRIVATE ACL entry (owner = the saver). Without it a home file has no
            // per-file entry and access rests entirely on the ancestor home folder's
            // PRIVATE entry resolving by canonical key — which fails on the datadir /
            // home-path seam, letting the walk-up reach the permissive /homes default.
            stampPrivateHomeAclIfNeeded(path, resNode, user, isNewFile);

            return resNode;
        }
    }

    /**
     * saiku#1907: when a brand-new file is saved under a user's home ({@code /homes/...}),
     * write a PRIVATE {@link AclEntry} (owner = {@code user}) into its parent folder's
     * {@code acl.json}, keyed by the file's own path. This makes home files self-describing
     * for {@link Acl2#getMethods}: it finds the file's own PRIVATE entry directly instead of
     * relying on the ancestor home-folder entry resolving across a datadir/home-path seam.
     *
     * <p>Best-effort and non-clobbering: only stamps a genuinely new file, only under
     * {@code /homes/}, and only when no per-file entry already exists (so a SECURED share the
     * owner set on the file is preserved). The {@link Acl2} constructor pre-loads the folder's
     * existing entries, so {@code serialize} merges rather than overwrites siblings.
     *
     * <p>saiku#1907 F2: the stamp is applied ONLY when the file's nearest effective ancestor
     * ACL is PRIVATE or absent — never inside a SECURED/PUBLIC (shared) folder, where a PRIVATE
     * per-file entry would lock the folder owner and every sharee out of a file saved into a
     * space they explicitly share. In a shared folder the file correctly inherits the folder ACL.
     */
    private void stampPrivateHomeAclIfNeeded(String path, File resNode, String user, boolean isNewFile) {
        if (!isNewFile || resNode == null || user == null || user.isEmpty() || !isUnderHome(path)) {
            return;
        }
        try {
            synchronized (Acl2.SIDECAR_LOCK) {
                Acl2 acl2 = new Acl2(resNode);
                if (userService != null) {
                    acl2.setAdminRoles(userService.getAdminRoles());
                    acl2.setHomesRoot(homesRoot());
                }
                AclType ancestorType = acl2.nearestAncestorAclType(resNode);
                boolean privateContext = (ancestorType == null || ancestorType == AclType.PRIVATE);
                if (privateContext && acl2.getEntry(resNode.getPath()) == null) {
                    acl2.addEntry(resNode.getPath(), new AclEntry(user, AclType.PRIVATE, null, null));
                    acl2.serialize(resNode);
                }
            }
        } catch (Exception e) {
            // Never fail the save because the ACL stamp failed; the getMethods fail-closed
            // guard (saiku#1907) still protects the file if the entry is absent.
            log.warn("Could not stamp per-file home ACL for {}", path, e);
        }
    }

    /**
     * Is {@code path} a repository path that lives inside the {@code /homes} tree? Tolerant of
     * leading separators and Windows back-slashes; used by saiku#1907's per-file home ACL stamp.
     */
    static boolean isUnderHome(String path) {
        if (path == null) {
            return false;
        }
        String p = path.replace('\\', '/');
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p.equals("homes") || p.startsWith("homes/");
    }

    public void removeFile(String path, String user, List<String> roles) throws RepositoryException {
        // saiku#2525: deleting the sidecar wipes every share and private entry in the folder.
        refuseAclSidecarPath(path);
        // saiku#896: delete used to be gated on canRead — strictly weaker
        // than the operation being performed. canRead is true for every
        // authenticated user on un-ACL'd nodes (the default), which made
        // delete a universal capability. canWrite is the correct minimum;
        // an admin retains delete via the canWrite "admin-roles" override
        // already baked into Acl2.
        File node = getFolder(path);
        Acl2 acl2 = new Acl2(node);
        acl2.setAdminRoles(userService.getAdminRoles());
        acl2.setHomesRoot(homesRoot());
        if (!acl2.canWrite(node, user, roles)) {
            throw new SaikuServiceException("You don't have permission to remove " + path);
        }

        File removed = this.getNode(path);
        removed.delete();
        // saiku#2525: a deleted node's per-file entry (or a legacy key for it) must not linger in
        // the parent's sidecar — best-effort, so an unreadable sidecar is left untouched.
        if (removed.getParentFile() != null) {
            synchronized (Acl2.SIDECAR_LOCK) {
                removeAclKey(removed.getParentFile(), removed.getPath());
            }
        }
    }

    public void moveFile(String source, String target, String user, List<String> roles) throws RepositoryException {
        // saiku#2525: the sidecar is reserved as both the source and the target — moving it away
        // strips every entry the folder carries, and moving another file onto it overwrites the
        // folder's ACL state as ordinary content.
        refuseAclSidecarPath(source);
        refuseAclSidecarPath(target);
        // #937: catalogue folder rename/move depends on this. It used to be an
        // empty stub, so RepositoryDatasourceManager.moveFile always returned
        // "Move Okay" while nothing actually moved — the move silently reverted on
        // reload. Implement a real filesystem move with the same canWrite ACL gate
        // removeFile uses (the node is removed from its old location) plus
        // path-traversal safety via getNode/resolveWithinDatadir on BOTH ends.
        // saiku#2521: decide on the resolved names of BOTH ends — a move is a descriptor write if
        // either the source or the target resolves to a *.sds descriptor.
        requireAdminForDatasourceDescriptor(source, roles);
        requireAdminForDatasourceDescriptor(target, roles);
        File src = getNode(source);
        if (!src.exists()) {
            throw new RepositoryException("Cannot move: source does not exist (" + source + ")");
        }
        Acl2 srcAcl = new Acl2(src);
        srcAcl.setAdminRoles(userService.getAdminRoles());
        srcAcl.setHomesRoot(homesRoot());
        if (!srcAcl.canWrite(src, user, roles)) {
            throw new SaikuServiceException("You don't have permission to move " + source);
        }
        // saiku#1903: a rename into *.sds (or into /datasources) is a descriptor write; both ends
        // were already gated above (saiku#2521) on the resolved file names.
        File dest = getNode(target);
        if (dest.exists()) {
            throw new RepositoryException("Cannot move: target already exists (" + target + ")");
        }
        File destParent = dest.getParentFile();
        // saiku#1907 N1 (#1934): require write permission on the nearest EXISTING ancestor of the
        // destination BEFORE creating any missing directories. The old code only checked canWrite
        // when destParent already existed, so a move into a not-yet-existing path (e.g.
        // /dashboards/<new>/x, /queries/..., /datasources/..., or a brand-new /homes/<name>)
        // skipped the ACL gate entirely and then mkdirs()'d it. A missing parent is NEVER
        // permission — resolve to the nearest existing ancestor and gate on that.
        File writeAnchor = (destParent != null && destParent.exists()) ? destParent : nearestExistingAncestor(dest);
        // Fail closed if there is no existing ancestor to gate on (unreachable today — dest comes
        // from resolveWithinDatadir so an ancestor always exists — but never treat "no anchor" as
        // permission).
        if (writeAnchor == null) {
            throw new SaikuServiceException("You don't have permission to write to " + target);
        }
        Acl2 destAcl = new Acl2(writeAnchor);
        destAcl.setAdminRoles(userService.getAdminRoles());
        destAcl.setHomesRoot(homesRoot());
        if (!destAcl.canWrite(writeAnchor, user, roles)) {
            throw new SaikuServiceException("You don't have permission to write to " + target);
        }
        // saiku#1907 N1: never let a non-admin create a NEW direct child of /homes other than
        // their own canonical home (defence-in-depth beyond the ancestor gate above).
        refuseForeignHomeChildCreation(dest, user, roles);
        // saiku#2525: a move must never become a way to strip or take over the ACL state beneath
        // the moved node. If the source carries ACL state of its own — a sidecar at or beneath it
        // (a directory), or a per-file entry for it in its parent's sidecar (a file) — the caller
        // needs GRANT on the source. A plain WRITE grantee could otherwise relocate another user's
        // PRIVATE folder into their own home and read it there; the previous check at the top of
        // this method covered the top node only, so the entries beneath it were dropped by the
        // move. Whatever IS permitted to move carries its entries along: sidecars inside a moved
        // directory are re-keyed under the new path, and a moved file's per-file entry migrates to
        // the destination parent's sidecar (see carryAclStateAfterMove below).
        if (subtreeHasAclState(src) && !srcAcl.canGrant(src, user, roles)) {
            throw new SaikuServiceException("You don't have permission to move " + source
                    + ": it carries ACL entries and you have no GRANT on it");
        }
        if (destParent != null && !destParent.exists() && !destParent.mkdirs()) {
            throw new RepositoryException("Cannot move: could not create destination folder for " + target);
        }
        // saiku#2525: capture BEFORE the move — src stops existing once Files.move lands.
        boolean srcIsDirectory = src.isDirectory();
        synchronized (Acl2.SIDECAR_LOCK) {
            try {
                Files.move(src.toPath(), dest.toPath());
            } catch (IOException e) {
                throw new RepositoryException("Failed to move " + source + " to " + target + ": " + e.getMessage());
            }
            // saiku#2525: carry the ACL state across the move (re-key sidecars under a moved directory;
            // migrate a moved file's per-file entry to the destination parent's sidecar).
            carryAclStateAfterMove(srcIsDirectory, src, dest);
        }
    }

    /**
     * saiku#2525: does {@code node} hold ACL state that a move would orphan or let the caller
     * strip? A directory: any sidecar at or beneath it. A file: a per-file entry for it in its
     * parent's sidecar (the folder's own entry lives in its own sidecar, which travels with it).
     * An unreadable sidecar counts as present — fail closed.
     */
    private boolean subtreeHasAclState(File node) {
        if (node.isDirectory()) {
            return containsAclSidecar(node);
        }
        if (node.getParentFile() == null || !new File(node.getParentFile(), ACL_SIDECAR_FILENAME).exists()) {
            return false;
        }
        try {
            return new Acl2(node).getEntry(node.getPath()) != null;
        } catch (Exception e) {
            log.debug("Could not read the sidecar state of a node being moved", e);
            return true;
        }
    }

    /** saiku#2525: does any sidecar ({@code acl.json}, any case) exist at or beneath {@code dir}? */
    private boolean containsAclSidecar(File dir) {
        if (new File(dir, ACL_SIDECAR_FILENAME).exists()) {
            return true;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            if (isAclSidecarFile(child) || (child.isDirectory() && containsAclSidecar(child))) {
                return true;
            }
        }
        return false;
    }

    /**
     * saiku#2525: after {@code src} was moved to {@code dest}, keep every entry in force at the
     * new location. A directory's sidecars (its own, and one per subfolder) travel with the tree;
     * their keys — absolute paths rooted at the old location — are re-keyed under the new one. A
     * file's per-file entry lives in its parent's sidecar, which does NOT move, so it migrates to
     * the destination parent's sidecar instead (and the stale key is dropped from the old one).
     * Best-effort: an unreadable sidecar is left untouched rather than truncated.
     */
    private void carryAclStateAfterMove(boolean srcIsDirectory, File src, File dest) {
        if (srcIsDirectory) {
            rekeyAclSidecarsUnder(dest, src.getPath(), dest.getPath());
            return;
        }
        File oldParent = src.getParentFile();
        File newParent = dest.getParentFile();
        if (oldParent == null || newParent == null) {
            return;
        }
        AclEntry entry = readAclEntry(oldParent, src.getPath());
        if (entry == null) {
            return;
        }
        removeAclKey(oldParent, src.getPath());
        addAclEntry(newParent, dest.getPath(), entry);
    }

    /** saiku#2525: the entry keyed {@code key} in {@code home}'s sidecar, or {@code null}. */
    private static AclEntry readAclEntry(File home, String key) {
        Map<String, AclEntry> map = readAclMap(new File(home, ACL_SIDECAR_FILENAME));
        if (map == null) {
            return null;
        }
        AclEntry entry = map.get(key);
        return entry != null ? entry : map.get(Acl2.canonicalKey(key));
    }

    /**
     * saiku#2525: remove the entry keyed {@code key} (exact or canonical form) from {@code home}'s
     * sidecar, if any. Best-effort on the write: an unreadable sidecar is left untouched rather
     * than truncating the surviving entries.
     */
    private static void removeAclKey(File home, String key) {
        File sidecar = new File(home, ACL_SIDECAR_FILENAME);
        Map<String, AclEntry> map = readAclMap(sidecar);
        if (map == null) {
            return;
        }
        boolean changed = map.remove(key) != null;
        changed |= map.remove(Acl2.canonicalKey(key)) != null;
        if (changed) {
            try {
                writeAclMap(sidecar, map);
            } catch (IOException e) {
                log.warn("Could not rewrite {} after removing a stale entry", sidecar.getName(), e);
            }
        }
    }

    /** saiku#2525: add or replace an entry in {@code home}'s sidecar, keyed canonically (Acl2's key form). */
    private static void addAclEntry(File home, String key, AclEntry entry) {
        File sidecar = new File(home, ACL_SIDECAR_FILENAME);
        Map<String, AclEntry> map = readAclMap(sidecar);
        if (map == null) {
            map = new TreeMap<>();
        }
        map.put(Acl2.canonicalKey(key), entry);
        try {
            writeAclMap(sidecar, map);
        } catch (IOException e) {
            log.warn("Could not write an ACL entry to {}", sidecar.getName(), e);
        }
    }

    /** saiku#2525: read a sidecar's key→entry map; {@code null} when absent or unreadable. */
    private static Map<String, AclEntry> readAclMap(File sidecar) {
        if (!sidecar.exists()) {
            return null;
        }
        try {
            return new ObjectMapper().readValue(sidecar, ACL_MAP_TYPE);
        } catch (Exception e) {
            log.warn("Could not read {} (saiku#2525)", sidecar.getName(), e);
            return null;
        }
    }

    /** saiku#2525: write a sidecar's key→entry map back. */
    private static void writeAclMap(File sidecar, Map<String, AclEntry> map) throws IOException {
        File parent = sidecar.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Could not create the folder for the ACL sidecar");
        }
        AtomicFiles.write(sidecar.toPath(), new ObjectMapper().writeValueAsString(map));
    }

    /**
     * saiku#2525: re-key every sidecar now rooted at {@code dir}: an entry whose key was written
     * against the old absolute path ({@code oldPath}, exact or canonical form) is rewritten under
     * {@code newPath}. Keys carry a path-boundary check, so {@code /old/pathevil} is never
     * mistaken for a child of {@code /old/path}.
     */
    private static void rekeyAclSidecarsUnder(File dir, String oldPath, String newPath) {
        String oldCanon = Acl2.canonicalKey(oldPath);
        String newCanon = Acl2.canonicalKey(newPath);
        rekeySidecar(new File(dir, ACL_SIDECAR_FILENAME), oldPath, newPath, oldCanon, newCanon);
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                rekeyAclSidecarsUnder(child, oldPath, newPath);
            } else if (isAclSidecarFile(child)) {
                rekeySidecar(child, oldPath, newPath, oldCanon, newCanon);
            }
        }
    }

    private static void rekeySidecar(File sidecar, String oldPath, String newPath, String oldCanon, String newCanon) {
        Map<String, AclEntry> map = readAclMap(sidecar);
        if (map == null) {
            return;
        }
        Map<String, AclEntry> rekeyed = new TreeMap<>();
        boolean changed = false;
        for (Map.Entry<String, AclEntry> e : map.entrySet()) {
            String key = e.getKey();
            String replacement = rewriteSidecarKey(key, oldPath, newPath);
            if (replacement == null) {
                replacement = rewriteSidecarKey(key, oldCanon, newCanon);
            }
            if (replacement == null) {
                rekeyed.put(key, e.getValue());
            } else {
                rekeyed.put(replacement, e.getValue());
                changed = true;
            }
        }
        if (changed) {
            try {
                writeAclMap(sidecar, rekeyed);
            } catch (IOException ex) {
                log.warn("Could not re-key {} after a move", sidecar.getName(), ex);
            }
        }
    }

    /** saiku#2525: {@code key} re-rooted from {@code oldPrefix} to {@code newPrefix}, or {@code null} when unrelated. */
    private static String rewriteSidecarKey(String key, String oldPrefix, String newPrefix) {
        if (key == null || oldPrefix == null || newPrefix == null || oldPrefix.isEmpty() || newPrefix.isEmpty()) {
            return null;
        }
        if (key.equals(oldPrefix)) {
            return newPrefix;
        }
        String oldPrefixWithSep = oldPrefix.endsWith(File.separator) ? oldPrefix : oldPrefix + File.separator;
        if (key.startsWith(oldPrefixWithSep)) {
            String newPrefixWithSep = newPrefix.endsWith(File.separator) ? newPrefix : newPrefix + File.separator;
            return newPrefixWithSep + key.substring(oldPrefixWithSep.length());
        }
        return null;
    }

    public Object saveInternalFile(Object file, String path, String type) throws RepositoryException {
        // saiku#2525: the dashboards/apps/notebooks doors funnel through here; a sidecar write is
        // an ACL takeover.
        refuseAclSidecarPath(path);
        File f = null;
        if (file == null) {
            int pos = path.lastIndexOf(sep);
            String filename = "." + sep + path.substring(pos + 1, path.length());
            this.createFolder(filename);

            return null;

        } else {

            // saiku#2748: replaced in one step; this used to delete the file and then write it again.
            f = this.createNode(path);
            try {
                AtomicFiles.write(f.toPath(), (String) file);
            } catch (IOException e) {
                log.error("Failed to write internal file {}", path, e);
            }

            return f;
        }
    }

    public Object saveBinaryInternalFile(InputStream file, String path, String type) throws RepositoryException {
        // saiku#2525: same reservation as the text save above, for the binary door.
        refuseAclSidecarPath(path);
        if (file == null) {
            // No content: create the directory node at the user-supplied path
            // (createNode resolves the path inside the datadir for us).
            return this.createNode(path);
        }
        // Resolve the target inside the repo *first* and write to it. The legacy
        // code used `"./" + basename` and `new FileOutputStream(filename)` which
        // wrote the bytes to the JVM working directory and silently lost the
        // intended directory structure (saiku#780 follow-up MEDIUM-1).
        File resNode = this.createNode(path);
        if (resNode.getParentFile() != null && !resNode.getParentFile().exists()) {
            resNode.getParentFile().mkdirs();
        }
        log.debug("Saving binary file to {}", resNode);

        try {
            AtomicFiles.write(resNode.toPath(), file::transferTo);
        } catch (IOException e) {
            log.error("Failed to write binary file to {}", resNode, e);
        }
        return resNode;
    }

    public String getFile(String s, String username, List<String> roles) throws RepositoryException {
        // saiku#2525: the sidecar's content discloses the server's absolute saiku-home path, every
        // grantee and the names of private files. It is never served as content.
        refuseAclSidecarPath(s);
        File node = getFolder(s);
        Acl2 acl2 = new Acl2(node);
        acl2.setAdminRoles(userService.getAdminRoles());
        acl2.setHomesRoot(homesRoot());
        if (!acl2.canRead(node, username, roles)) {
            throw new RepositoryException();
        }

        Path resolved = resolveWithinDatadirChecked(s);
        byte[] encoded = new byte[0];
        try {
            encoded = Files.readAllBytes(resolved);
        } catch (IOException e) {
            log.debug("Missing file", e);
        }

        try {
            return new String(encoded, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            log.debug("Couldn't convert file", e);
        }
        return null;
    }

    public String getInternalFile(String s) throws RepositoryException {
        // saiku#2525: dashboards/apps/notebooks/history/embed reads funnel through here.
        refuseAclSidecarPath(s);
        byte[] encoded = new byte[0];
        Path resolved = resolveWithinDatadirChecked(s);
        try {
            encoded = Files.readAllBytes(resolved);
        } catch (IOException e) {
            log.debug("Missing file", e);
        }
        try {
            return new String(encoded, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            log.debug("Couldn't convert file", e);
        }
        return null;
    }

    public InputStream getBinaryInternalFile(String s) throws RepositoryException {
        // saiku#2525: same reservation as the text read above, for the binary read.
        refuseAclSidecarPath(s);
        Path path = resolveWithinDatadirChecked(s);
        try {
            byte[] f = Files.readAllBytes(path);
            return new ByteArrayInputStream(f);
        } catch (IOException e) {
            log.debug("Missing binary file", e);
        }
        return null;
    }

    public void removeInternalFile(String s) throws RepositoryException {
        // saiku#2525: deleting the sidecar through the internal door wipes every entry in the folder.
        refuseAclSidecarPath(s);
        this.getNode(s).delete();
    }

    public List<MondrianSchema> getAllSchema() throws RepositoryException {

        String[] extensions = new String[1];
        extensions[0] = "xml";

        String datadir = getDatadir();
        File testFile = new File(datadir);

        if (!testFile.exists()) {
            testFile.mkdirs();
        }

        Collection<File> files = FileUtils.listFiles(new File(datadir + "datasources"), extensions, true);
        List<MondrianSchema> schema = new ArrayList<>();

        for (File file : files) {
            // try-with-resources so each Scanner (and its file handle) is closed (saiku#1191).
            try (Scanner scanner = new Scanner(file)) {

                while (scanner.hasNextLine()) {
                    String line = scanner.nextLine();
                    if (line.contains("<Schema")) {
                        MondrianSchema ms = new MondrianSchema();
                        ms.setName(file.getName());

                        ms.setPath(file.getPath()
                                .substring(
                                        this.getDatadir().length() - 2,
                                        file.getPath().length()));
                        schema.add(ms);
                        break;
                    }
                }
            } catch (FileNotFoundException e) {
                // handle this
            }
        }

        return schema;
    }

    public List<IRepositoryObject> getAllFiles(List<String> type, String username, List<String> roles) {
        try {
            return getRepoObjects(this.getFolder("/"), type, username, roles, false);
        } catch (Exception e) {
            log.error("Failed to list repo objects at root", e);
        }
        return null;
    }

    public List<IRepositoryObject> getAllFiles(List<String> type, String username, List<String> roles, String path)
            throws RepositoryException {

        // saiku#2525: the sidecar is not listed as content (it would disclose the server's
        // absolute paths through the tree).
        refuseAclSidecarPath(path);
        File file = this.getNode(path);
        if (file.exists()) {
            try {
                return getRepoObjects(this.getFolder(path), type, username, roles, true);
            } catch (Exception e) {
                log.error("Failed to list repo objects under {}", path, e);
            }
        }

        return null;
    }

    /**
     * saiku#2533: this used to ignore {@link File#delete()}'s result entirely, so an admin
     * deleting a datasource got a silent no-op whenever the resolved path was wrong (or the
     * OS refused). Return the actual outcome; the datasource manager turns a false into a
     * typed error instead of a 200 OK.
     */
    @Override
    public boolean deleteFile(String datasourcePath) {
        File n;
        try {
            // saiku#2525: never delete the sidecar through the datasource path either.
            refuseAclSidecarPath(datasourcePath);
            n = getFolder(fixPath(datasourcePath));
        } catch (RepositoryException e) {
            log.error("Could not remove file " + datasourcePath, e);
            return false;
        }
        boolean deleted = n.delete();
        if (!deleted) {
            // saiku#1933 (CWE-117): log the resolved path, not the raw caller input, and keep
            // it a debug-level detail out of any surfaced message.
            log.error("Could not remove file {}", n.getPath());
        }
        return deleted;
    }

    private AclEntry getAclObj(String path) {
        File node = null;
        try {
            // getFolder → resolveWithinDatadir → the real File (the broken
            // getFolderNode/getAllFoldersInCurrentDirectory stub returned null,
            // so every ACL read silently produced a default entry). Key the
            // lookup by the node's absolute path to match how entries are
            // persisted by setACL/seedAcl and read by Acl2.getMethods (#940).
            node = getFolder(path);
        } catch (RepositoryException e) {
            log.error("Could not get file", e);
        }
        Acl2 acl2 = new Acl2(node);
        acl2.setAdminRoles(userService.getAdminRoles());
        acl2.setHomesRoot(homesRoot());
        AclEntry entry = node != null ? acl2.getEntry(node.getPath()) : null;
        if (entry == null) entry = new AclEntry();
        return entry;
    }

    public AclEntry getACL(String object, String username, List<String> roles) {
        // saiku#2525: ACL questions are answered about protected nodes, never about the sidecar
        // itself; only the ACL API may see ACL state, and only through GRANT.
        refuseAclSidecarPath(object);
        File node = null;
        try {
            node = getFolder(object);
        } catch (RepositoryException e) {
            log.error("Could not get file/folder", e);
        }
        Acl2 acl2 = new Acl2(node);
        acl2.setAdminRoles(userService.getAdminRoles());
        acl2.setHomesRoot(homesRoot());

        if (acl2.canGrant(node, username, roles)) {
            return getAclObj(object);
        }

        return null;
    }

    public void setACL(String object, String acl, String username, List<String> roles) throws RepositoryException {

        // saiku#2525: only the ACL API changes ACLs, and it changes the entries of protected nodes,
        // never the sidecar file itself.
        refuseAclSidecarPath(object);
        ObjectMapper mapper = new ObjectMapper();
        log.debug("Set ACL to " + object + " : " + acl);
        AclEntry ae = null;
        try {
            ae = mapper.readValue(acl, AclEntry.class);
        } catch (IOException e) {
            log.error("Could not read ACL blob", e);
        }

        File node = null;
        try {
            node = getFolder(object);
        } catch (RepositoryException e) {
            log.error("Could not get file/folder " + object, e);
        }

        synchronized (Acl2.SIDECAR_LOCK) {
            Acl2 acl2 = new Acl2(node);
            acl2.setAdminRoles(userService.getAdminRoles());
            acl2.setHomesRoot(homesRoot());

            if (acl2.canGrant(node, username, roles)) {
                if (node != null) {
                    // Key by absolute path (was the relative `object`, which never
                    // matched getMethods' file.getPath() lookup) and let serialize
                    // write to the node's acl-home — its parent folder's acl.json
                    // for a file — so a per-dashboard ACL actually persists and is
                    // enforced. The constructor pre-loaded sibling entries, so this
                    // merges instead of clobbering them (#940).
                    acl2.addEntry(node.getPath(), ae);
                    try {
                        acl2.store(node);
                    } catch (IOException e) {
                        throw new RepositoryException("Could not store the permissions of " + object, e);
                    }
                }
            }
        }
    }

    public List<MondrianSchema> getInternalFilesOfFileType(String type) throws RepositoryException {
        List<MondrianSchema> ds = new ArrayList<>();

        String[] extensions = new String[1];
        extensions[0] = "xml";
        Collection<File> files = FileUtils.listFiles(new File(getDatadir()), extensions, true);

        for (File file : files) {

            String p = file.getPath();

            MondrianSchema m = new MondrianSchema();
            m.setName(file.getName());
            m.setPath(p);
            m.setType(type);

            ds.add(m);
        }

        return ds;
    }

    @Override
    public void createFileMixin(String type) throws RepositoryException {}

    public List<DataSource> getAllDataSources() throws RepositoryException {

        List<DataSource> ds = new ArrayList<>();

        String[] extensions = new String[1];
        extensions[0] = "sds";
        // Workspace scoping: getDatadir() resolves to the current request's
        // workspace subdir (e.g. <append>/<workspace>/) when workspaces=true
        // and a session.workspace attribute is set; otherwise it falls back
        // to <append>/unknown/ — the legacy single-tenant behaviour.
        //
        // Previously this listed `new File(append)` which is the ROOT of
        // all workspaces, recursively. That made `workspaces=true` cosmetic
        // for datasource discovery — every tenant saw every other tenant's
        // SDS files. The fix is a one-line swap to the same path resolver
        // every other read/write method on this class already uses.
        //
        // saiku#2521: list ONLY the /datasources subtree. The recursive listing used to walk the
        // whole datadir, so a descriptor planted anywhere else — a user's writable home, dropped
        // past the write-side guard by a trailing-separator spelling — was loaded at start-up and
        // on every admin-role discover/refresh, exactly like one an admin placed in
        // /datasources. Descriptors are admin-managed content that only ever lives there
        // (saveDataSource writes to /datasources/<name>.sds); getAllSchema already lists only this
        // subtree. commons-io's listFiles returns an empty collection when the directory does not
        // exist, so a fresh install without /datasources is unaffected.
        Collection<File> files = FileUtils.listFiles(new File(getDatadir() + "datasources"), extensions, true);

        for (File file : files) {
            JAXBContext jaxbContext = null;
            try {
                jaxbContext = JAXBContext.newInstance(DataSource.class);
            } catch (JAXBException e) {
                log.error("Could not read XML", e);
            }
            DataSource d = null;
            if (jaxbContext != null) {
                try (InputStream stream = FileUtils.openInputStream(file)) {
                    // XXE-hardened: route the InputStream through a SAX parser with DOCTYPE
                    // declarations and external entities disabled (see SecureXml).
                    d = (DataSource) SecureXml.secureUnmarshal(jaxbContext, stream);
                } catch (Exception e) {
                    log.error("Could not read XML from {}", file, e);
                }
            }

            if (d != null) {
                decryptPassword(d, file);
                d.setPath(file.getPath());
                if (file.getParentFile().isDirectory()) {
                    String p = file.getParent();
                    p = p.replace("\\", "/");
                    String[] s = p.split("/");

                    log.debug("p split: " + p);
                    String[] t = append.split("/");

                    // saiku#1871: this used to rename every datasource it loaded to
                    // "<parentDir>_<storedName>". With workspaces off — the only mode OSS runs in —
                    // that directory is always the default "unknown", so the prefix carried no
                    // information at all: `foodmart.sds` was surfaced to every user, every URL and
                    // every MDX unique name as `unknown_foodmart`.
                    //
                    // It is off by default now. saiku#1869 first taught datasource lookup to accept
                    // BOTH spellings, so existing saved queries, dashboards and apps — which bake
                    // the prefixed name into their connection field and into
                    // [unknown_foodmart].[FoodMart]... unique names — keep resolving untouched. No
                    // migration, and anything still asking for the old name simply finds it.
                    //
                    // The property restores the old behaviour for anyone whose own tooling matches
                    // on the prefixed spelling beyond what that alias covers.
                    if (isWorkspacePrefixEnabled() && !workspaces && !s[s.length - 2].equals(t[t.length - 1])) {
                        d.setName(s[s.length - 2] + "_" + (d != null ? d.getName() : ""));
                    }
                }

                ds.add(d);
            }
        }

        return ds;
    }

    /**
     * Gives a loaded descriptor its password in plain text. A descriptor from before saiku#2781 has it in
     * plain text on disk as well, and is written again with an encrypted one.
     */
    private static void decryptPassword(DataSource ds, File file) {
        if (StringUtils.isBlank(ds.getPassword())) {
            return;
        }
        if (Boolean.parseBoolean(ds.getEncryptpassword())) {
            String stored = ds.getPassword();
            try {
                ds.setPassword(CryptoUtil.decrypt(stored));
                ds.setEncryptpassword(null);
                if (stored.startsWith("v2:")) {
                    return;
                }
                // An older format: write it again.
            } catch (RuntimeException e) {
                if (stored.startsWith("v2:")) {
                    // Left as it is, so that saving it does not lose it.
                    log.error("The password in {} cannot be decrypted. Is this the key of this installation?", file, e);
                    return;
                }
                // Until saiku#2781 nothing read the flag, so the password can be plain text after all.
                ds.setEncryptpassword(null);
            }
        }
        try {
            AtomicFiles.write(file.toPath(), toXml(ds));
            log.info("Encrypted the password in {}", file);
        } catch (IOException | RuntimeException e) {
            log.warn("The password in {} is still in plain text: the file could not be written", file, e);
        }
    }

    /** The descriptor file, with the password encrypted. */
    private static String toXml(DataSource ds) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        String password = ds.getPassword();
        String encrypted = ds.getEncryptpassword();
        if (StringUtils.isNotBlank(password) && !Boolean.parseBoolean(encrypted)) {
            ds.setPassword(CryptoUtil.encrypt(password));
            ds.setEncryptpassword("true");
        }
        try {
            JAXBContext jaxbContext = JAXBContext.newInstance(DataSource.class);
            Marshaller jaxbMarshaller = jaxbContext.createMarshaller();

            // output pretty printed
            jaxbMarshaller.setProperty(Marshaller.JAXB_FORMATTED_OUTPUT, true);

            jaxbMarshaller.marshal(ds, baos);

        } catch (JAXBException e) {
            throw new IllegalStateException("Could not write the datasource as XML", e);
        } finally {
            ds.setPassword(password);
            ds.setEncryptpassword(encrypted);
        }
        return baos.toString(StandardCharsets.UTF_8);
    }

    public void saveDataSource(DataSource ds, String path, String user) throws RepositoryException {
        String xml = toXml(ds);

        int pos = path.lastIndexOf(sep);
        // File n = getFolder(path.substring(0, pos));
        File f = this.createNode(path);
        // saiku#1933: pin the charset explicitly. This used to be `baos.toString()` (decoding
        // the JAXB bytes with the platform default) plus `new FileWriter(f)` (encoding them
        // back with the platform default again) -- two implicit default-charset round trips.
        // Harmless on the shipped JRE 21 (UTF-8 default since JEP 400), but on a host launched
        // with e.g. -Dfile.encoding=ISO-8859-1 or a Cp1252 default locale, an accented
        // datasource name in the .sds descriptor would be re-encoded into mojibake and the
        // name read back on the next load would not match the file it was stored under.
        try {
            AtomicFiles.write(f.toPath(), xml);
        } catch (IOException e) {
            log.error("Failed to save datasource file", e);
        }
    }

    public byte[] exportRepository() throws RepositoryException, IOException {
        return null;
    }

    public void restoreRepository(byte[] xml) throws RepositoryException, IOException {}

    public RepositoryFile getFile(String fileUrl) {
        fileUrl = fixPath(fileUrl);

        File n = null;
        try {
            n = getFolder(fileUrl);
        } catch (RepositoryException e) {
            log.error("Failed to resolve folder {}", fileUrl, e);
        }

        return new RepositoryFile(n != null ? n.getName() : null, null, null, fileUrl);
    }

    public Object getRepository() {
        return null;
    }

    public void setRepository(Object repository) {
        // this.repository = repository;
    }

    public Object getRepositoryObject() {
        return null;
    }

    private List<IRepositoryObject> getRepoObjects(
            File root, List<String> fileType, String username, List<String> roles, boolean includeparent)
            throws Exception {
        List<IRepositoryObject> repoObjects = new ArrayList<IRepositoryObject>();
        ArrayList<File> objects = new ArrayList<>();

        if (root.isDirectory()) {
            this.listf(root.getAbsolutePath(), objects);

        } else {
            objects = new ArrayList<>();
            // saiku#2525: a listing aimed straight at the sidecar returns nothing, not the sidecar.
            if (!isAclSidecarFile(root)) {
                objects.add(root);
            }
        }

        Acl2 acl = new Acl2(root);
        acl.setAdminRoles(userService.getAdminRoles());
        acl.setHomesRoot(homesRoot());

        for (File file : objects) {
            try {
                // saiku#2525: the ACL sidecar is infrastructure, not content — it never appears in
                // a listing (its content is a map of the server's absolute paths).
                if (!file.isHidden() && !isAclSidecarFile(file)) {
                    String filename = file.getName();
                    String relativePath = file.getPath();
                    String datadir = getDatadir();

                    if (relativePath.startsWith(datadir) && datadir.length() >= 0) { // If we have an absolute path
                        relativePath = relativePath.substring(
                                datadir.length(), relativePath.length()); // Make it relative to the datadir
                    }

                    relativePath = relativePath.replace("\\", "/");

                    // saiku#1907 F6: run the ACL check against the ABSOLUTE on-disk file, not the
                    // datadir-relative string. new File(relativePath) resolves against the JVM CWD
                    // (nothing there), so on a case-sensitive FS (Linux/CI) every acl.json read
                    // missed and getMethods walked up to a null parent -> NONE, making non-admin
                    // catalogue listings come back EMPTY (admins were masked by the role
                    // short-circuit). The absolute file finds the real acl.json chain.
                    if (acl.canRead(file, username, roles)) {
                        List<AclMethod> acls = acl.getMethods(file, username, roles);

                        if (file.isFile()) {
                            if (!fileType.isEmpty()) {
                                for (String ft : fileType) {
                                    if (!filename.endsWith(ft)) {
                                        continue;
                                    }

                                    String extension = FilenameUtils.getExtension(file.getPath());
                                    String owner = acl.getOwner(file);
                                    long modified = file.lastModified();
                                    repoObjects.add(new RepositoryFileObject(
                                            filename,
                                            "#" + relativePath,
                                            extension,
                                            relativePath,
                                            acls,
                                            owner,
                                            modified));
                                }
                            }
                        }

                        if (file.isDirectory()) {
                            repoObjects.add(new RepositoryFolderObject(
                                    filename,
                                    "#" + relativePath,
                                    relativePath,
                                    acls,
                                    getRepoObjects(file, fileType, username, roles, false)));
                        }
                    }
                }
            } catch (Exception ex) {
                // If a problem happens when handling one file, it will still return the repoObjects list
                log.warn("Skipping unreadable repo entry", ex);
            }
        }

        // Just after it has filled the repoObjects, sort it alphabetically, putting the directories first
        Collections.sort(repoObjects, new Comparator<IRepositoryObject>() {
            public int compare(IRepositoryObject o1, IRepositoryObject o2) {
                if (o1.getType().equals(IRepositoryObject.Type.FOLDER)
                        && o2.getType().equals(IRepositoryObject.Type.FILE)) return -1;
                if (o1.getType().equals(IRepositoryObject.Type.FILE)
                        && o2.getType().equals(IRepositoryObject.Type.FOLDER)) return 1;
                return o1.getName().toLowerCase().compareTo(o2.getName().toLowerCase());
            }
        });

        return repoObjects;
    }

    private void listf(String directoryName, ArrayList<File> files) {
        if (directoryName == null || files == null) return;

        File directory = new File(fixPath(directoryName));

        // get all the files from a directory
        File[] fList = directory.listFiles();

        if (fList != null && fList.length > 0) {
            Collections.addAll(files, fList);
        }
    }

    /**
     * Create {@code <datadir>/<path>} (mkdirs) and return the resolved
     * filesystem {@link File} pointing at it.
     *
     * <p>Historically returned {@code new File(fixPath(path))} — i.e. the
     * unresolved repo-relative path like {@code "/homes"} — which on Unix
     * was interpreted as a filesystem-absolute path under the root
     * directory. Downstream {@link Acl2#serialize} calls then tried to
     * write {@code /homes/acl.json} (the OS root) and failed silently via
     * Jackson's catch block, leaving the supposed default ACLs absent on
     * disk. The new return value is the actual data-dir-relative File so
     * ACLs land where the caller expects (closes the latent bug behind
     * saiku#948).
     *
     * <p>saiku#1906 SEC follow-up: this used to build the target via raw string
     * concatenation ({@code fixPath(getDatadir() + path)}) with no bounds check, so a
     * {@code ../} segment in {@code path} escaped the datadir. That's reachable with
     * caller-controlled input via {@link #createUser(String)} (every login / admin
     * add-user path is {@code "/homes/" + username}) and the {@code saveFile} /
     * {@code saveInternalFile} null-content branches. Now resolves through the same
     * {@link #resolveWithinDatadir(String)} guard {@link #createNode(String)} uses,
     * fail-closed.
     */
    private File createFolder(String path) {
        path = fixPath(path);
        File resolved;
        try {
            resolved = resolveWithinDatadir(path).toFile();
        } catch (RepositoryException | InvalidPathException e) {
            // Preserve historical signature (no checked exception) by throwing unchecked.
            // Path-traversal attempts are programmer / attacker errors, not flow control.
            // saiku#1906 SEC follow-up (CWE-117): don't echo the raw path into the message --
            // Paths.get() accepts a newline character on Linux, so a crafted path would be
            // log-line injection once this surfaces in a REST 500 body or a log.error call
            // site. The raw value is still available in the cause, for debugging.
            throw new SaikuServiceException("Path traversal attempt rejected", e);
        }
        resolved.mkdirs();
        return resolved;
    }

    private File[] getAllFoldersInCurrentDirectory(String path) {
        return null;
    }

    private void delete(String folder) {
        folder = fixPath(folder);
        File file;
        try {
            file = resolveWithinDatadir(folder).toFile();
        } catch (RepositoryException | InvalidPathException e) {
            // saiku#1933: InvalidPathException (NUL byte, a stray ':' on Windows) means
            // Paths.get() itself rejected the input -- fail closed exactly as createNode() does,
            // rather than letting a raw InvalidPathException surface as a REST 500.
            // saiku#1933 (CWE-117): the message is constant -- Paths.get() accepts a newline
            // character on Linux, so embedding the raw path here would be log-line injection
            // once this lands in a log line. The raw value is logged at DEBUG only, and stays
            // available on the exception's cause for debugging.
            log.warn("Refusing to delete a path that escapes the datadir", e);
            log.debug("Refused delete of path: {}", folder);
            return;
        }
        file.delete();
    }

    private File getFolder(String path) throws RepositoryException {
        return this.getNode(path);
    }

    /**
     * saiku#1907 F7: the real {@code <datadir>/homes} container for the current context, used to
     * anchor {@link Acl2}'s home-isolation guard so it can't be impersonated by a nested or
     * elsewhere-named {@code homes} folder. Best-effort — null on any resolution problem, which
     * leaves {@link Acl2} on its name-based fallback.
     */
    private File homesRoot() {
        try {
            return getNode(sep + "homes");
        } catch (Exception e) {
            return null;
        }
    }

    /** The nearest ancestor of {@code f} that exists on disk, or null. saiku#1907 N1. */
    private static File nearestExistingAncestor(File f) {
        File p = f == null ? null : f.getParentFile();
        while (p != null && !p.exists()) {
            p = p.getParentFile();
        }
        return p;
    }

    /** Does {@code roles} carry an admin role? Mirrors {@link #requireAdminForDatasourceDescriptor}. */
    private boolean callerIsAdmin(List<String> roles) {
        List<String> adminRoles = userService != null ? userService.getAdminRoles() : null;
        if (adminRoles == null || adminRoles.isEmpty()) {
            adminRoles = java.util.Collections.singletonList("ROLE_ADMIN");
        }
        return roles != null && !java.util.Collections.disjoint(roles, adminRoles);
    }

    /** Best-effort canonical path string (falls back to a normalised absolute path). */
    private static String canonicalPathString(File f) {
        try {
            return f.getCanonicalPath();
        } catch (Exception e) {
            return f.getAbsoluteFile().toPath().normalize().toString();
        }
    }

    /**
     * saiku#1907 N1: a non-admin may create a NEW direct child of the {@code /homes} container only
     * if it is their OWN canonical home. Any missing node on the path to {@code dest} that would be
     * a direct child of {@code /homes} is refused fail-closed for a foreign name — closing the
     * moveFile vector that let an attacker plant another user's {@code /homes/<name>}.
     */
    private void refuseForeignHomeChildCreation(File dest, String user, List<String> roles) {
        if (callerIsAdmin(roles)) {
            return;
        }
        File homes = homesRoot();
        if (homes == null || dest == null) {
            return;
        }
        String homesCanon = canonicalPathString(homes);
        File cur = dest;
        while (cur != null && !cur.exists()) {
            File parent = cur.getParentFile();
            if (parent != null
                    && canonicalPathString(parent).equals(homesCanon)
                    && !Usernames.sameUser(cur.getName(), user)) {
                throw new SaikuServiceException("Only an administrator or the owner may create a home folder");
            }
            cur = parent;
        }
    }

    private File getNode(String path) {
        path = fixPath(path);
        try {
            return resolveWithinDatadir(path).toFile();
        } catch (RepositoryException | InvalidPathException e) {
            // Preserve historical signature (no checked exception) by throwing unchecked.
            // Path-traversal attempts are programmer / attacker errors, not flow control.
            // saiku#1933: catch InvalidPathException alongside RepositoryException so getNode
            // matches createNode/createFolder. An illegal character (NUL, or ':' on Windows) in
            // a caller-supplied path makes Paths.get() itself throw; letting that escape raw
            // surfaces as an opaque 500 rather than the same fail-closed rejection every other
            // path-traversal attempt gets.
            // saiku#1933 (CWE-117): don't echo the raw path into the message -- Paths.get()
            // accepts a newline character on Linux, so a crafted path would be log-line
            // injection once this surfaces in a REST 500 body or a log.error call site. Same
            // treatment as createNode(); the raw value is still available on the cause.
            log.debug("Rejecting path: {}", path);
            throw new SaikuServiceException("Path traversal attempt rejected", e);
        }
    }

    /**
     * Resolve {@code userPath} against {@link #getDatadir()} and refuse anything that
     * escapes the resolved data directory (defends against {@code ../} traversal and
     * absolute paths pointing outside the repo root). Symlink-based escapes are not
     * covered here — they need {@link Path#toRealPath} which only works for existing
     * paths, so handle separately if/when relevant.
     */
    private Path resolveWithinDatadir(String userPath) throws RepositoryException {
        if (userPath == null) {
            throw new RepositoryException("Path must not be null");
        }
        Path base = Paths.get(getDatadir()).toAbsolutePath().normalize();
        Path candidate = Paths.get(userPath);
        Path resolved;
        if (candidate.isAbsolute() && userPath.startsWith(getDatadir())) {
            // Truly filesystem-absolute path already inside the datadir — keep as-is.
            resolved = candidate.normalize();
        } else {
            // Saiku treats leading-{slash} paths like {@code "/etc/foo"} as REPO-relative
            // (i.e. {@code <datadir>/etc/foo}), not as filesystem-absolute. The legacy
            // implementation got this for free via string concat ({@code datadir + path});
            // we have to strip the leading separator so {@link Path#resolve} keeps the
            // segment relative on Unix.
            String stripped = userPath;
            while (stripped.startsWith("/") || stripped.startsWith("\\")) {
                stripped = stripped.substring(1);
            }
            resolved = base.resolve(stripped).normalize();
        }
        if (!resolved.startsWith(base)) {
            // saiku#1933 (CWE-117): the message is deliberately constant. This message reaches
            // a REST response body and several log.error call sites, and Paths.get() accepts a
            // newline character on Linux -- so embedding the raw caller path here lets an
            // attacker forge log lines. The raw value is logged at DEBUG and carried on the
            // exception's cause (message/cause) for debugging.
            log.debug("Rejecting path that escapes the datadir: {}", userPath);
            throw new RepositoryException("Path traversal attempt rejected");
        }
        return resolved;
    }

    /**
     * {@link #resolveWithinDatadir(String)} with its unchecked escape hatch closed (saiku#1933).
     *
     * <p>{@code resolveWithinDatadir} calls {@code Paths.get()}, which throws
     * {@link InvalidPathException} — unchecked — for input the platform refuses outright: a NUL
     * byte on any OS, or a {@code ':'} inside a segment on Windows. The read entry points that
     * call it directly declare {@link RepositoryException}, so a raw {@code InvalidPathException}
     * escaping them reaches a REST caller as an opaque 500 instead of the clean rejection every
     * other bad path gets. {@code createNode}/{@code createFolder}/{@code getNode}/{@code delete}
     * do the same against the unchecked {@link SaikuServiceException}.
     *
     * <p>The message is constant for the same CWE-117 reason as the traversal rejection: a
     * rejected path is caller input, and the raw value is available on the cause.
     */
    private Path resolveWithinDatadirChecked(String userPath) throws RepositoryException {
        try {
            return resolveWithinDatadir(userPath);
        } catch (InvalidPathException e) {
            log.debug("Rejecting a path the platform refused to parse", e);
            throw new RepositoryException("Illegal path", e);
        }
    }

    /**
     * Resolve {@code filename} strictly inside the datadir and return the (not-yet-created)
     * {@link File} node, via the same {@link #resolveWithinDatadir(String)} guard the read paths
     * ({@link #getNode(String)}) already use.
     *
     * <p>Historically this concatenated the datadir with the caller-supplied path with no bounds
     * check at all — unlike the read side — so a {@code ../} sequence (including one arriving via
     * an unsanitised datasource name written straight into {@code <datadir>/datasources/<name>.sds}
     * or {@code <name>-csv.json}) escaped the repo root on every write funnelled through here:
     * {@link #saveInternalFile}, {@link #saveBinaryInternalFile}, {@link #saveDataSource}, and the
     * {@code saveFile} path (closes saiku#1906, CWE-22). Fails closed: a path that normalises
     * outside the datadir throws unchecked, mirroring {@link #getNode(String)}.
     */
    private File createNode(String filename) {
        filename = fixPath(filename);
        try {
            File nodeFile = resolveWithinDatadir(filename).toFile();
            log.debug("Creating file:" + nodeFile);
            return nodeFile;
        } catch (RepositoryException | InvalidPathException e) {
            // Preserve historical signature (no checked exception) by throwing unchecked.
            // Path-traversal attempts are programmer / attacker errors, not flow control.
            // InvalidPathException (e.g. a NUL byte or a stray ':' on Windows) means
            // Paths.get() itself rejected the input — fail closed the same way.
            // saiku#1906 SEC follow-up (CWE-117): don't echo the raw filename into the
            // message -- Paths.get() accepts a newline character on Linux, so a crafted
            // path would be log-line injection once this surfaces in a REST 500 body or a
            // log.error call site. The raw value is still available in the cause, for
            // debugging.
            throw new SaikuServiceException("Path traversal attempt rejected", e);
        }
    }

    private HttpSession getSession() {
        try {
            return sessionRegistry.getSession();
        } catch (Exception e) {
            log.debug("Error while fetching the HTTPSession", e);
        }

        return null;
    }

    private String getDatadir() {
        HttpSession session = getSession(); // Use a variable instead of a method call for debugging purposes

        if (session != null && !bootstrapping) {
            try {
                if (workspaces && session.getAttribute(ORBIS_WORKSPACE_DIR) != null) {
                    String workspace = (String) session.getAttribute(ORBIS_WORKSPACE_DIR);
                    workspace = cleanse(workspace);
                    log.debug("Check " + append + "/" + workspace + "/ exists");
                    if (!new File(append + "/" + workspace + "/").exists()) {
                        bootstrapping = true;
                        try {
                            new File(append + "/" + workspace).mkdirs();
                            this.start(userService);
                        } finally {
                            bootstrapping = false;
                        }
                    }

                    log.debug("Workspace directory set to:" + workspace);
                    return fixPath(append + "/" + workspace + "/");
                } else {
                    log.debug("Workspace directory set to: unknown/");
                    if (!new File(append + "/unknown/homes").exists()) {
                        bootstrapping = true;
                        try {
                            new File(append + "/unknown").mkdirs();
                            this.start(userService);
                        } finally {
                            bootstrapping = false;
                        }
                    }

                    return fixPath(append + "/unknown/");
                }
            } catch (Exception ex) {
                // This exception is expected at Saiku boot
            }
        }

        String basePath = fixPath(append + "/unknown");

        if (!bootstrapping && !new File(fixPath(basePath + "/homes")).exists()) {
            bootstrapping = true;
            try {
                new File(basePath).mkdirs();
                this.start(userService);
            } catch (RepositoryException e) {
                log.error("Error while starting the repository manager", e);
            } finally {
                bootstrapping = false;
            }
        }

        return fixPath(append + "unknown/");
    }

    private String cleanse(String workspace) {
        workspace = workspace.replace("\\", "/");
        if (!workspace.endsWith("/")) {
            return workspace + "/";
        }
        return workspace + "/";
    }

    private String fixPath(String path) {
        if (path != null) {
            while (path.contains("//")) {
                path = path.replace("//", "/");
            }
        }
        return path;
    }
}
