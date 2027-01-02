/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Append-only audit log of every AI API call (saiku#906). One JSON line per
 * call written to {@code ${saiku.home}/logs/ai-audit.jsonl}, capturing the
 * call's <em>shape</em> ({@link AiAuditEntry}) — never the prompt content or any
 * cell values. Audit-trail is a compliance requirement (SOC 2, ISO 27001, NHS
 * DSPT, HIPAA): without it the answer to "what did your AI feature send
 * yesterday?" is "we don't know".
 *
 * <p><b>Append-only by design.</b> Records are never silently pruned or
 * overwritten — an audit log that drops its own entries fails the audit. A file
 * that reaches {@code ai.audit.maxFileMb} (default 50) is renamed to
 * {@code ai-audit.jsonl.<number>} and a new one begins (saiku#2795). Saiku never
 * deletes the old ones; archive them as your retention rules ask. Text from a
 * caller is cut to {@value #MAX_FIELD} characters.
 *
 * <p>Thread-safe: a per-instance lock serialises appends. {@link #recent} reads
 * the file fresh each call (audit reads are admin/ops, not hot-path). Failures
 * to write are logged but never thrown — auditing must not break the call it
 * audits, though a write failure is itself logged loudly as it is a compliance
 * gap.
 */
public class AiAuditLog {

    private static final Logger log = LoggerFactory.getLogger(AiAuditLog.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** System property to disable auditing entirely (default ON — compliance). */
    public static final String PROP_ENABLED = "ai.audit.enabled";
    /** System property to override the audit file location. */
    public static final String PROP_FILE = "ai.audit.file";

    /** System property for the size at which a new file begins, in MB. */
    public static final String PROP_MAX_FILE_MB = "ai.audit.maxFileMb";

    static final int MAX_FIELD = 300;
    /** How many lines one read looks at, so that a filter without matches ends too. */
    private static final int MAX_LINES_READ = 200_000;

    private final long maxFileBytes = Math.max(1, Integer.getInteger(PROP_MAX_FILE_MB, 50)) * 1024L * 1024L;
    /** Line counts of the finished files, which never change again. */
    private final Map<Path, Long> finishedCounts = new ConcurrentHashMap<>();

    private final Path file;
    private final boolean enabled;
    private final ReentrantLock writeLock = new ReentrantLock();

    /** Production constructor — resolves the file path + enabled flag from
     *  system properties / {@code saiku.home}, and logs the posture once. */
    public AiAuditLog() {
        this(resolveDefaultFile(), !"false".equalsIgnoreCase(System.getProperty(PROP_ENABLED, "true")));
        if (enabled) {
            log.info("AI audit log ENABLED -> {}", file);
        } else {
            log.info("AI audit log DISABLED ({}=false)", PROP_ENABLED);
        }
    }

    /** Explicit constructor for tests / programmatic wiring. */
    public AiAuditLog(Path file, boolean enabled) {
        this.file = file;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Path getFile() {
        return file;
    }

    private static Path resolveDefaultFile() {
        String override = System.getProperty(PROP_FILE);
        if (override != null && !override.isBlank()) {
            return Paths.get(override);
        }
        String home = System.getProperty("saiku.home");
        Path base = (home != null && !home.isEmpty()) ? Paths.get(home) : Paths.get("saiku-home");
        return base.resolve("logs").resolve("ai-audit.jsonl");
    }

    /**
     * Append one audit record. Stamps {@code ts} (UTC, second precision) if the
     * caller left it null. Never throws — a failure to audit is logged but must
     * not break the AI call being audited.
     */
    public void record(AiAuditEntry entry) {
        if (!enabled || entry == null) {
            return;
        }
        if (entry.ts == null) {
            entry.ts = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        }
        writeLock.lock();
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            limitText(entry);
            String line = MAPPER.writeValueAsString(entry) + "\n";
            rotateIfFull();
            Files.write(
                    file, line.getBytes(StandardCharsets.UTF_8), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // Loud: a missing audit entry is a compliance gap, not noise.
            log.error("AI audit WRITE FAILED for {} {} — entry lost: {}", entry.endpoint, entry.user, e.toString());
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Read recent audit entries newest-first, optionally filtered. The file is
     * append-chronological, so we read it backwards until the page is full. Intended
     * for the admin read endpoint (low frequency); not a hot path.
     *
     * @param limit max entries to return (clamped to [1, 5000]); 0/negative → 100
     * @param offset entries to skip from the newest end (for pagination)
     * @param userFilter only entries for this user when non-blank
     * @param sinceIso only entries with {@code ts >= sinceIso} (ISO-8601 UTC) when non-blank
     */
    public List<AiAuditEntry> recent(int limit, int offset, String userFilter, String sinceIso) {
        int cap = limit <= 0 ? 100 : Math.min(limit, 5000);
        int skip = Math.max(0, offset);
        List<AiAuditEntry> out = new ArrayList<>();
        int seen = 0;
        int lines = 0;
        for (Path part : filesNewestFirst()) {
            try (ReverseLines reader = new ReverseLines(part)) {
                String line;
                while ((line = reader.next()) != null) {
                    if (++lines > MAX_LINES_READ) {
                        return out;
                    }
                    AiAuditEntry e = parse(line);
                    if (e == null) {
                        continue;
                    }
                    if (sinceIso != null && !sinceIso.isBlank() && (e.ts == null || e.ts.compareTo(sinceIso) < 0)) {
                        continue;
                    }
                    if (userFilter != null && !userFilter.isBlank() && !userFilter.equals(e.user)) {
                        continue;
                    }
                    if (seen++ < skip) {
                        continue;
                    }
                    out.add(e);
                    if (out.size() >= cap) {
                        return out;
                    }
                }
            } catch (IOException e) {
                log.warn("AI audit read failed for {}: {}", part, e.toString());
            }
        }
        return out;
    }

    /** Total number of audit lines on disk (for the read endpoint's paging meta). */
    public long count() {
        long total = 0;
        for (Path part : filesNewestFirst()) {
            total += part.equals(file) ? lines(part) : finishedCounts.computeIfAbsent(part, AiAuditLog::lines);
        }
        return total;
    }

    private static long lines(Path part) {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(part))) {
            long n = 0;
            int previous = '\n';
            for (int b = in.read(); b >= 0; b = in.read()) {
                if (b == '\n' && previous != '\n') {
                    n++;
                }
                previous = b;
            }
            return n;
        } catch (IOException e) {
            log.warn("AI audit read failed for {}: {}", part, e.toString());
            return 0;
        }
    }

    private static AiAuditEntry parse(String line) {
        if (line.isBlank()) {
            return null;
        }
        try {
            return MAPPER.readValue(line, AiAuditEntry.class);
        } catch (Exception parse) {
            log.debug("Skipping unparseable audit line: {}", parse.toString());
            return null;
        }
    }

    /** A tool or cube name comes from the caller and can be as long as a request (saiku#2795). */
    private static void limitText(AiAuditEntry entry) {
        for (Field field : AiAuditEntry.class.getFields()) {
            if (field.getType() != String.class || Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            try {
                String text = (String) field.get(entry);
                if (text != null && text.length() > MAX_FIELD) {
                    field.set(entry, text.substring(0, MAX_FIELD) + "…");
                }
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** Called with the write lock held. */
    private void rotateIfFull() throws IOException {
        if (!Files.exists(file) || Files.size(file) < maxFileBytes) {
            return;
        }
        List<Path> files = filesNewestFirst();
        int next = files.stream().mapToInt(this::number).max().orElse(0) + 1;
        Files.move(file, file.resolveSibling(file.getFileName() + "." + next));
    }

    /** 0 for the current file and for any file that is not part of the log. */
    private int number(Path part) {
        String prefix = file.getFileName() + ".";
        String name = part.getFileName().toString();
        String rest = name.startsWith(prefix) ? name.substring(prefix.length()) : "";
        return rest.matches("[0-9]{1,9}") ? Integer.parseInt(rest) : 0;
    }

    private List<Path> filesNewestFirst() {
        List<Path> files = new ArrayList<>();
        Path dir = file.toAbsolutePath().getParent();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> listing = Files.list(dir)) {
                listing.filter(p -> number(p) > 0)
                        .sorted(Comparator.comparingInt(this::number).reversed())
                        .map(p -> file.resolveSibling(p.getFileName()))
                        .forEach(files::add);
            } catch (IOException e) {
                log.warn("AI audit read failed for {}: {}", dir, e.toString());
            }
        }
        if (Files.isReadable(file)) {
            files.add(0, file);
        }
        return files;
    }

    /** The lines of a file from the last to the first, without loading the whole file. */
    private static final class ReverseLines implements AutoCloseable {
        private static final int BLOCK = 64 * 1024;
        private final RandomAccessFile in;
        private final ArrayDeque<String> ready = new ArrayDeque<>();
        private byte[] tail = new byte[0];
        private long position;

        ReverseLines(Path path) throws IOException {
            in = new RandomAccessFile(path.toFile(), "r");
            position = in.length();
        }

        String next() throws IOException {
            while (ready.isEmpty() && position > 0) {
                int size = (int) Math.min(BLOCK, position);
                byte[] block = new byte[size + tail.length];
                in.seek(position - size);
                in.readFully(block, 0, size);
                System.arraycopy(tail, 0, block, size, tail.length);
                position -= size;
                int start = 0;
                if (position > 0) {
                    while (start < block.length && block[start] != '\n') {
                        start++;
                    }
                    tail = Arrays.copyOfRange(block, 0, start);
                    if (start == block.length) {
                        continue; // a line longer than what was read
                    }
                }
                for (String line : new String(block, start, block.length - start, StandardCharsets.UTF_8).split("\n")) {
                    ready.push(line);
                }
            }
            return ready.poll();
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /**
     * Fingerprint a set of schema names (dims / hierarchies / levels / measures)
     * sent to the AI surface. Sorted + de-duped so the digest is order-stable,
     * then SHA-256. Returns {@code sha256:<hex>}, or null for an empty/null set.
     * The point is to prove <em>what shape</em> of metadata crossed without
     * storing the metadata itself.
     */
    public static String fingerprint(Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return null;
        }
        TreeSet<String> sorted = new TreeSet<>();
        for (String n : names) {
            if (n != null && !n.isBlank()) {
                sorted.add(n);
            }
        }
        if (sorted.isEmpty()) {
            return null;
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(String.join("\n", sorted).getBytes(StandardCharsets.UTF_8));
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format(Locale.ROOT, "%02x", b));
            }
            return "sha256:" + hex;
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the JLS — unreachable.
            return null;
        }
    }
}
