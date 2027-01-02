/*
 *   Copyright 2026 Spicule Ltd
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 */
package org.saiku.service.sqlworkbench;

import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.calcite.avatica.util.Quoting;
import org.apache.calcite.sql.SqlCall;
import org.apache.calcite.sql.SqlFunction;
import org.apache.calcite.sql.SqlIdentifier;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.SqlNode;
import org.apache.calcite.sql.SqlNodeList;
import org.apache.calcite.sql.parser.SqlParseException;
import org.apache.calcite.sql.parser.SqlParser;

/**
 * Read-only guard for the SQL workbench (saiku#1107 phase 1, hardened by saiku#2318, closed by
 * saiku#2522). Rejects anything that isn't a single pure query before it ever reaches a JDBC
 * driver, and returns the exact statement text the caller must execute — the validated statement
 * IS the executed statement.
 *
 * <p>saiku#2318: the original guard only checked the statement's <em>leading keyword</em> against
 * an allowlist, which any statement whose first word looks read-only defeats: {@code EXPLAIN
 * ANALYZE DELETE …} actually executes the DML on PostgreSQL/H2/DuckDB/MySQL, a data-modifying CTE
 * ({@code WITH d AS (DELETE … RETURNING 1) SELECT …} on PostgreSQL) starts with {@code WITH}, and
 * H2/DuckDB/MySQL host-file primitives ({@code SELECT FILE_WRITE(...)}, {@code SELECT * FROM
 * CSVREAD(...)}, {@code SELECT LOAD_FILE(...)}) start with {@code SELECT}. The guard now parses
 * the statement (Apache Calcite's {@link SqlParser}, already on the classpath) and walks the parse
 * tree:
 *
 * <ol>
 *   <li>only a top-level pure query is accepted — {@code SELECT} / set operations / {@code VALUES}
 *       / {@code TABLE} / {@code DESCRIBE}, optionally wrapped in {@code WITH} or {@code ORDER BY};
 *   <li>{@code EXPLAIN} is rejected outright (at minimum its {@code ANALYZE} form executes the
 *       statement it explains — and the plan output was never worth the risk);
 *   <li>every node in the tree is checked for DML/DDL ({@code INSERT}/{@code UPDATE}/{@code
 *       DELETE}/{@code MERGE}) and for known side-effecting functions (host-file read/write, H2
 *       {@code CSV*}, DuckDB {@code read_*} / {@code query()}, MySQL {@code LOAD_FILE}), and a
 *       function in {@code FROM} must be one of a few that only make rows (saiku#2780);
 *   <li>statements the parser cannot read at all are <b>rejected</b> (fail closed), except the
 *       mainstream read-only introspection forms the parser has no grammar for — {@code SHOW …},
 *       {@code DESC <table>} — which keep a single-statement lexical check only. Those are
 *       read-only in every dialect Saiku ships drivers for.
 * </ol>
 *
 * <p>saiku#2598: a statement neither grammar can parse is STILL rejected — the guard stays
 * fail-closed. A genuine write remains a read-only policy violation even when Calcite cannot
 * parse its dialect syntax; other parse failures are reported as a <b>syntactic</b> problem (see
 * {@link SqlSyntaxException}): the message carries the standard grammar's line/column and a short
 * reason, so a typo does not read like a permission problem.
 *
 * <p>saiku#2522: a parse of the raw text is NOT enough, because the validated statement and the
 * executed one can still differ where a dialect's comment or escape semantics disagree with the
 * parser's. The guard therefore normalises the submitted text with <b>conservative engine
 * semantics</b> before parsing, and the service executes the normalised, parse-validated text:
 *
 * <ul>
 *   <li><b>comments are stripped</b> — the scanner ends a {@code --} comment at the earliest
 *       place any shipped engine ends one ({@code \r}, {@code \n} or EOF; H2, PostgreSQL and
 *       DuckDB all end it at {@code \r}, while Calcite's lexer does not), and a block comment at
 *       the first {@code *&#47;}. The stripped text is what is parsed and what is executed, so no
 *       engine can re-interpret a comment that the guard has already read past;
 *   <li><b>a {@code --} comment terminated by a bare {@code \r} (not {@code \r\n}) is rejected</b>
 *       — engines disagree on where such a comment ends, so the text cannot be validated
 *       reliably. Fail closed;
 *   <li><b>JDBC escapes are rejected</b> — any {@code {} outside quotes/comments ({@code {fn
 *       FILE_READ(...)}}, {@code {ts …}}, {@code {oj …}}). Calcite parses {@code {fn …}} into a
 *       call whose operator name is not the bare function name the deny-list matches, and the
 *       driver rewrites the escape before executing, so the validated statement and the executed
 *       one would differ;
 *   <li><b>MySQL/MariaDB executable conditional comments are rejected</b> — {@code /*!…*&#47;},
 *       {@code /*NNNNN…*&#47;} and {@code /*M!…*&#47;}, which parsers skip as comments but the
 *       engine runs as code. Optimizer hints ({@code /*+ … *&#47;}) are ordinary comments here;
 *   <li><b>MySQL backtick identifiers are quoted text</b> to the scanner, so a `` ` ``-quoted
 *       identifier cannot hide a block-comment opener;
 *   <li><b>stacked statements are rejected</b> — anything non-blank after a top-level {@code ;},
 *       computed on the stripped text so a comment cannot hide it;
 *   <li><b>unbalanced quotes are rejected</b> — a quote still open at end of input.
 * </ul>
 *
 * <p>This remains one layer of a multi-layer defense: {@link SqlWorkbenchService} additionally
 * disables JDBC escape processing on the {@code Statement}, enforces a session-level read-only
 * mode on the backends that support one (fail closed), and the datasource can only be reached by
 * a user holding {@code ROLE_SQL_EXEC}/{@code ROLE_ADMIN}.
 */
public final class ReadOnlySqlGuard {

    /**
     * Introspection keywords kept on a lexical allowance because Calcite has no grammar for them
     * ({@code DESC}) or Saiku dialects use forms Calcite cannot read ({@code SHOW}). They are
     * read-only in every mainstream dialect: SHOW/DESCRIBE never modify data on PostgreSQL, MySQL,
     * H2 or DuckDB. The allowance applies only to a statement that survived the strict raw scan
     * (single statement, quotes balanced, no escapes, no executable comments). Everything the
     * parser CAN read must parse as a pure query — there is no lexical allowance for SELECT/WITH,
     * because that is exactly the hole saiku#2318 describes.
     */
    private static final Set<String> LEXICAL_ALLOWLIST = Set.of("SHOW", "DESCRIBE", "DESC");

    /** Write-capable and DDL statements that must retain the policy verdict when Calcite's
     *  grammar cannot parse a dialect form. This classifies a refusal; it never allows execution. */
    private static final Set<String> WRITE_OR_DDL_KEYWORDS = Set.of(
            "INSERT",
            "UPDATE",
            "DELETE",
            "MERGE",
            "REPLACE",
            "UPSERT",
            "CREATE",
            "DROP",
            "TRUNCATE",
            "ALTER",
            "GRANT",
            "REVOKE",
            "COPY",
            "SET",
            "LOCK",
            "CALL",
            "EXEC",
            "EXECUTE",
            "DO",
            "VACUUM",
            "ANALYZE",
            "REFRESH",
            "COMMENT",
            "RENAME",
            "ATTACH",
            "DETACH",
            "PRAGMA",
            "EXPLAIN",
            "LOAD",
            "BEGIN",
            "USE",
            "INSTALL");

    /** Parse-tree node kinds accepted as the top-level statement. All pure queries. */
    private static final Set<SqlKind> ALLOWED_TOP_LEVEL_KINDS = EnumSet.of(
            SqlKind.SELECT,
            SqlKind.VALUES,
            SqlKind.WITH,
            SqlKind.ORDER_BY,
            SqlKind.EXPLICIT_TABLE,
            SqlKind.DESCRIBE_TABLE,
            SqlKind.UNION,
            SqlKind.INTERSECT,
            SqlKind.EXCEPT,
            SqlKind.MINUS);

    /** Node kinds that modify data or a schema wherever they appear in the tree. */
    private static final Set<SqlKind> FORBIDDEN_KINDS = EnumSet.of(
            SqlKind.INSERT,
            SqlKind.UPDATE,
            SqlKind.DELETE,
            SqlKind.MERGE,
            SqlKind.EXPLAIN,
            SqlKind.CREATE_TABLE,
            SqlKind.CREATE_VIEW,
            SqlKind.CREATE_INDEX,
            SqlKind.DROP_TABLE,
            SqlKind.DROP_VIEW,
            SqlKind.DROP_INDEX,
            SqlKind.TRUNCATE_TABLE,
            SqlKind.ALTER_TABLE,
            SqlKind.ALTER_VIEW);

    /**
     * Backend built-ins that read or write host files, reach the network, change the session or the
     * server, or execute SQL handed to them as a string — all reachable from an innocent-looking {@code
     * SELECT}. Compared with every part of the name ({@code UTL_HTTP.REQUEST}), ignoring case and quotes.
     */
    private static final Set<String> FORBIDDEN_FUNCTIONS = Set.of(
            // H2
            "LINK_SCHEMA",
            "ABORT_SESSION",
            "CANCEL_SESSION",
            // DuckDB
            "QUERY",
            "QUERY_TABLE",
            "GETENV",
            "GLOB",
            "SNIFF_CSV",
            "CHECKPOINT",
            "FORCE_CHECKPOINT",
            "WHICH_SECRET",
            // MySQL and MariaDB
            "LOAD_FILE",
            "SYS_EXEC",
            "SYS_EVAL",
            "SLEEP",
            "BENCHMARK",
            "GET_LOCK",
            "RELEASE_LOCK",
            "RELEASE_ALL_LOCKS",
            // PostgreSQL (and every PG_ function that is not in HARMLESS_PG_FUNCTIONS)
            "SET_CONFIG",
            "SETVAL",
            "NEXTVAL",
            "QUERY_TO_XML",
            "QUERY_TO_XMLSCHEMA",
            "QUERY_TO_XML_AND_XMLSCHEMA",
            "CURSOR_TO_XML",
            "TS_STAT",
            // SQL Server
            "OPENROWSET",
            "OPENQUERY",
            "OPENDATASOURCE",
            "OPENXML",
            "FN_GET_AUDIT_FILE",
            "FN_XE_FILE_TARGET_READ_FILE",
            "FN_TRACE_GETTABLE",
            // ClickHouse
            "URL",
            "FILE",
            "REMOTE",
            "REMOTESECURE",
            "CLUSTER",
            "CLUSTERALLREPLICAS",
            "EXECUTABLE",
            "JDBC",
            "ODBC",
            "MYSQL",
            "POSTGRESQL",
            "MONGODB",
            "REDIS",
            "SQLITE",
            "GCS",
            "HUDI",
            // Oracle
            "HTTPURITYPE",
            "FTPURITYPE",
            "DBURITYPE",
            "BFILENAME",
            // BigQuery, Databricks and Spark
            "EXTERNAL_QUERY",
            "REFLECT",
            "JAVA_METHOD",
            "HTTP_REQUEST",
            "REMOTE_QUERY");

    /** Families of such functions. */
    private static final List<String> FORBIDDEN_PREFIXES = List.of(
            "FILE_", // H2
            "CSV",
            "READ_", // DuckDB, Databricks
            "PARQUET_",
            "ICEBERG",
            "DELTA_",
            "DELTALAKE",
            "POSTGRES_",
            "MYSQL_",
            "SQLITE_",
            "PG_", // PostgreSQL
            "LO_",
            "DBLINK",
            "S3", // ClickHouse
            "HDFS",
            "AZUREBLOBSTORAGE",
            "XP_", // SQL Server
            "UTL_", // Oracle
            "DBMS_",
            "SYSTEM$"); // Snowflake

    private static final Set<String> HARMLESS_PG_FUNCTIONS = Set.of(
            "PG_TYPEOF",
            "PG_SIZE_PRETTY",
            "PG_SIZE_BYTES",
            "PG_COLUMN_SIZE",
            "PG_RELATION_SIZE",
            "PG_TABLE_SIZE",
            "PG_INDEXES_SIZE",
            "PG_TOTAL_RELATION_SIZE",
            "PG_DATABASE_SIZE",
            "PG_ENCODING_TO_CHAR",
            "PG_GET_CONSTRAINTDEF",
            "PG_GET_EXPR",
            "PG_GET_INDEXDEF",
            "PG_GET_USERBYID",
            "PG_GET_VIEWDEF",
            "PG_TABLE_IS_VISIBLE");

    /** The only functions that may stand in {@code FROM}: they make rows out of their arguments. */
    private static final Set<String> TABLE_FUNCTIONS = Set.of(
            "UNNEST",
            "GENERATE_SERIES",
            "GENERATE_SUBSCRIPTS",
            "GENERATE_DATE_ARRAY",
            "SEQUENCE",
            "RANGE",
            "SYSTEM_RANGE",
            "NUMBERS",
            "FLATTEN",
            "EXPLODE",
            "STRING_SPLIT",
            "SPLIT_TO_TABLE",
            "REGEXP_SPLIT_TO_TABLE",
            "JSON_TABLE",
            "JSON_EACH",
            "JSONB_EACH",
            "JSON_ARRAY_ELEMENTS",
            "JSONB_ARRAY_ELEMENTS",
            "TUMBLE",
            "HOP",
            "SESSION");

    /** Second parse pass: MySQL backtick quoting, which the default (double-quote) grammar rejects. */
    private static final SqlParser.Config BACKTICK_CONFIG =
            SqlParser.configBuilder().setQuoting(Quoting.BACK_TICK).build();

    /**
     * saiku#2598: a statement the guard could not parse is a SYNTAX problem, not a permission
     * problem — the caller must fix the SQL, not look for a grant they do not have. Still an
     * {@link IllegalArgumentException} (the guard stays fail-closed, and every existing catch of
     * that type keeps working), but distinguishable so {@link SqlWorkbenchService} can answer
     * {@code SQL_SYNTAX_ERROR} instead of {@code READ_ONLY_VIOLATION}. The message is safe to
     * show a {@code ROLE_SQL_EXEC} user: it never carries a stack trace or Java class name.
     */
    public static final class SqlSyntaxException extends IllegalArgumentException {

        private static final long serialVersionUID = 1L;

        private SqlSyntaxException(String message) {
            super(message);
        }
    }

    private ReadOnlySqlGuard() {}

    /**
     * What the comment- and quote-aware raw scan found about the submitted text. The scan never
     * changes quoting or token order — it strips comments and flags the constructs that would let
     * the engine execute something other than what a parse of the stripped text validates.
     *
     * @param strippedText      the submitted text with comments removed (each replaced by one
     *                          space); this is the text that is parsed and executed
     * @param jdbcEscape        a {@code {} appears outside quotes/comments (JDBC escape syntax)
     * @param executableComment a MySQL/MariaDB executable conditional comment ({@code /*!}, {@code
     *                          /*NNNNN}, {@code /*M!}) appears outside quotes
     * @param crTerminatedComment a {@code --} comment terminated by a bare {@code \r} (not {@code
     *                          \r\n}) — engines disagree on where it ends
     * @param stacked           a non-blank statement follows a top-level {@code ;} (on the stripped
     *                          text)
     * @param unbalancedQuote   a {@code '}/{@code "}/{@code `} quote is still open at end of input
     */
    private record ScanResult(
            String strippedText,
            boolean jdbcEscape,
            boolean executableComment,
            boolean crTerminatedComment,
            boolean stacked,
            boolean unbalancedQuote) {}

    /**
     * Validates {@code sql} and returns the statement text the caller must execute: the submitted
     * text with comments stripped, guaranteed single, pure read-only, and free of constructs a
     * dialect could re-interpret behind a parse. The returned text is the validated statement —
     * the service executes it verbatim, so the check and the execution can never disagree.
     *
     * @throws IllegalArgumentException when {@code sql} is blank, carries more than one statement,
     *     is not a pure read-only query, contains a JDBC escape, an executable conditional comment
     *     or a CR-terminated line comment, or cannot be parsed at all. The message is safe to
     *     return to the caller — syntax errors may quote the single offending token, capped in
     *     length, and the message never carries class names, stack frames or the full SQL text.
     */
    public static String validatedStatement(String sql) {
        if (sql == null || sql.isBlank()) {
            throw new IllegalArgumentException("SQL statement is empty");
        }
        ScanResult scan = scanRaw(sql);
        if (scan.jdbcEscape()) {
            throw new IllegalArgumentException(
                    "JDBC escape sequences ({fn …}, {ts …}) are not allowed in the SQL workbench");
        }
        if (scan.executableComment()) {
            throw new IllegalArgumentException("Executable conditional comments are not allowed in the SQL workbench");
        }
        if (scan.crTerminatedComment()) {
            throw new IllegalArgumentException(
                    "Line comments ending in a lone carriage return are not allowed in the SQL workbench");
        }
        if (scan.stacked()) {
            throw new IllegalArgumentException("Only a single SQL statement is allowed in the SQL workbench");
        }
        // saiku#2598: a quote still open at end of input is its own, concrete syntax error —
        // the user must fix the string, not hunt for a permission problem.
        if (scan.unbalancedQuote()) {
            throw new SqlSyntaxException(
                    "Unterminated string or identifier quote: a quote is still open at the end of the statement. "
                            + "Only read-only statements can be run in the SQL workbench.");
        }

        String statement = stripTrailingSemicolon(scan.strippedText()).strip();
        ParseResult parsed = parse(statement);
        if (parsed.node() != null) {
            if (!ALLOWED_TOP_LEVEL_KINDS.contains(parsed.node().getKind())) {
                throw new IllegalArgumentException(
                        "Only read-only queries (SELECT / WITH / VALUES / TABLE / DESCRIBE) are allowed here");
            }
            checkTree(parsed.node());
            return statement;
        }

        // Neither grammar reads it. The only allowance left is a strict lexical one: a single,
        // comment-free statement starting with a read-only introspection keyword. Anything else
        // fails closed. Writes retain the policy verdict; other parse failures use the standard
        // grammar's position and reason in a syntax error (saiku#2598).
        if (LEXICAL_ALLOWLIST.contains(firstWord(statement).toUpperCase(Locale.ROOT))) {
            // saiku#2780: DESC ANALYZE SELECT … runs the query on MySQL, and DESCRIBE TABLE url(…)
            // opens the address on ClickHouse. Plain introspection calls nothing and selects nothing.
            if (RUNS_SOMETHING.matcher(maskQuotedText(statement)).find()) {
                throw new IllegalArgumentException(
                        "SHOW and DESCRIBE are allowed only for the name of a table or a setting");
            }
            return statement;
        }
        // Calcite's core grammar cannot read many DDL and dialect DML forms. They are still
        // policy refusals, as are SELECT INTO and PostgreSQL data-modifying CTEs (#2318).
        if (WRITE_OR_DDL_KEYWORDS.contains(firstWord(statement).toUpperCase(Locale.ROOT))
                || containsSelectInto(statement)
                || containsDataModifyingCte(statement)) {
            throw new IllegalArgumentException(
                    "Only read-only queries are allowed here; the statement could not be parsed as one");
        }
        throw new SqlSyntaxException(syntaxMessage(parsed.error()));
    }

    private static final Pattern RUNS_SOMETHING = Pattern.compile(
            "\\(|\\b(?:SELECT|WITH|FROM\\s+FILE|ANALYZE|INSERT|UPDATE|DELETE)\\b", Pattern.CASE_INSENSITIVE);

    /** Outcome of the two-pass parse: a node when some grammar accepted the statement, otherwise
     *  the STANDARD grammar's exception — its position is the one the message reports (saiku#2598). */
    private record ParseResult(SqlNode node, SqlParseException error) {}

    /** Upper bound on the caller-facing syntax message — a pathological parser message cannot flood
     *  the response, and the message stays one safe-to-show line-shaped string (saiku#2598). */
    private static final int MAX_SYNTAX_MESSAGE_LENGTH = 400;

    /** JavaCC's "Encountered <token image> at line L, column C" — the offending token, escaped. */
    private static final Pattern ENCOUNTERED =
            Pattern.compile("Encountered \"((?:[^\"\\\\]|\\\\.)*)\" at line (\\d+), column (\\d+)");

    /** PostgreSQL permits writes inside CTE bodies, which Calcite cannot parse as a statement. */
    private static final Pattern DATA_MODIFYING_CTE = Pattern.compile(
            "\\bAS\\s*(?:(?:NOT\\s+)?MATERIALIZED\\s*)?\\(\\s*(?:INSERT|UPDATE|DELETE|MERGE)\\b",
            Pattern.CASE_INSENSITIVE);

    /** SELECT INTO writes a table or file in the supported dialects; Calcite may not parse it. */
    private static final Pattern SELECT_OR_INTO = Pattern.compile("\\bSELECT\\b|\\bINTO\\b", Pattern.CASE_INSENSITIVE);

    private static boolean containsSelectInto(String statement) {
        Matcher keywords = SELECT_OR_INTO.matcher(maskQuotedText(statement));
        boolean sawSelect = false;
        while (keywords.find()) {
            if ("SELECT".equalsIgnoreCase(keywords.group())) {
                sawSelect = true;
            } else if (sawSelect) {
                return true;
            }
        }
        return false;
    }

    /** The DML keyword must start a CTE body, not appear inside a string or quoted identifier. */
    private static boolean containsDataModifyingCte(String statement) {
        if (!"WITH".equalsIgnoreCase(firstWord(statement))) {
            return false;
        }
        return DATA_MODIFYING_CTE.matcher(maskQuotedText(statement)).find();
    }

    /** Preserve keyword positions while excluding string literals and quoted identifiers. */
    private static String maskQuotedText(String statement) {
        StringBuilder unquoted = new StringBuilder(statement.length());
        char quote = 0;
        for (int i = 0; i < statement.length(); i++) {
            char c = statement.charAt(i);
            if (quote != 0) {
                unquoted.append(' ');
                if (c == quote) {
                    if (i + 1 < statement.length() && statement.charAt(i + 1) == quote) {
                        unquoted.append(' ');
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
                unquoted.append(' ');
            } else {
                unquoted.append(c);
            }
        }
        return unquoted.toString();
    }

    /** Builds the caller-safe message for a statement neither grammar could parse: the standard
     *  grammar's position, a short reason, and the standing read-only sentence. No stack trace,
     *  no Java class name, and truncated so a pathological parser message cannot flood the
     *  response (saiku#2598). Package-visible to test Calcite's non-JavaCC message shape. */
    static String syntaxMessage(SqlParseException error) {
        String raw = error.getMessage() == null ? "" : error.getMessage();
        String near = encounteredToken(raw);
        String where = "SQL syntax error at line " + posLine(error) + ", column " + posColumn(error);
        if (near != null) {
            where += " near \"" + elide(near, MAX_ECHOED_TOKEN_LENGTH) + "\"";
        }
        String reasonText = elide(reason(error, raw, near), MAX_ECHOED_REASON_LENGTH);
        // The expected-token list can end in an ellipsis already — no second period after it.
        String joiner = reasonText.endsWith("…") ? " — " : ". ";
        return truncate(
                where + ": " + reasonText + joiner + "Only read-only statements can be run in the SQL workbench.");
    }

    /** Caps for the parts of the syntax message that can be arbitrarily long (the echoed token
     *  and the reason). Eliding them BEFORE the message is assembled guarantees the position,
     *  the reason and the read-only sentence always fit inside {@link #MAX_SYNTAX_MESSAGE_LENGTH}
     *  — truncation of the assembled message would drop exactly the parts that matter (saiku#2598). */
    private static final int MAX_ECHOED_TOKEN_LENGTH = 60;

    private static final int MAX_ECHOED_REASON_LENGTH = 200;

    /** Shortens {@code text} to at most {@code max} characters, marking the cut with "...". */
    private static String elide(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max - 3) + "...";
    }

    /** A short, safe reason for the parse failure. The one shape this is specific about is the
     *  classic single-quote-around-a-identifier mistake the issue is titled after: the parser
     *  met a string literal where an identifier was expected. */
    private static String reason(SqlParseException error, String raw, String near) {
        if (near != null && isStringLiteral(near) && expectsIdentifier(error)) {
            String bare = near.substring(1, near.length() - 1);
            return "table names are identifiers — use " + bare + " or \"" + bare + "\", not " + near;
        }
        if (near != null) {
            String expected = expectedTokens(error);
            return expected.isEmpty() ? "unexpected token" : "expected one of: " + expected;
        }
        // No "Encountered …" sentence (e.g. Calcite's own semantic failures): the first line of
        // the parser's message is the reason. Sanitized — never a class name or stack frame.
        return firstSentence(sanitize(raw))
                .replaceFirst("\\s+at line \\d+, column \\d+\\.?$", "")
                .replaceFirst("\\.+$", "");
    }

    private static int posLine(SqlParseException error) {
        return error.getPos() == null ? 1 : error.getPos().getLineNum();
    }

    private static int posColumn(SqlParseException error) {
        return error.getPos() == null ? 1 : error.getPos().getColumnNum();
    }

    /** The offending token from a JavaCC "Encountered …" sentence, JavaCC escapes removed. */
    private static String encounteredToken(String message) {
        Matcher m = ENCOUNTERED.matcher(message);
        if (!m.find()) {
            return null;
        }
        return unescape(m.group(1));
    }

    /** A string literal in an identifier slot looks like 'text' — single-quoted, never empty. */
    private static boolean isStringLiteral(String token) {
        return token.length() >= 2 && token.charAt(0) == '\'' && token.charAt(token.length() - 1) == '\'';
    }

    /** Whether the parser was expecting any form of identifier where it hit {@code near}. */
    private static boolean expectsIdentifier(SqlParseException error) {
        try {
            return error.getExpectedTokenNames().stream().anyMatch(name -> name != null && name.contains("IDENTIFIER"));
        } catch (RuntimeException noTokenNames) {
            return false;
        }
    }

    /** A compact, capped "expected one of: …" summary from the parser's token expectations. */
    private static String expectedTokens(SqlParseException error) {
        try {
            Set<String> names = new LinkedHashSet<>();
            for (String name : error.getExpectedTokenNames()) {
                if (name != null && !name.isBlank()) {
                    names.add(name);
                }
                if (names.size() == 5) {
                    break;
                }
            }
            return String.join(", ", names) + (names.size() == 5 ? ", …" : "");
        } catch (RuntimeException noTokenNames) {
            return "";
        }
    }

    /** Removes the JavaCC backslash escapes the lexer puts into a reported token image. */
    private static String unescape(String tokenText) {
        StringBuilder out = new StringBuilder(tokenText.length());
        for (int i = 0; i < tokenText.length(); i++) {
            char c = tokenText.charAt(i);
            if (c == '\\' && i + 1 < tokenText.length()) {
                out.append(tokenText.charAt(++i));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Strips fully-qualified class names a parser message could carry (saiku#2598: never a
     *  class name in a caller-facing message). */
    private static String sanitize(String message) {
        return message == null
                ? ""
                : message.replaceFirst("\\b[A-Za-z_$][A-Za-z0-9_$]*(?:\\.[A-Za-z_$][A-Za-z0-9_$]*){2,}\\b", "")
                        .strip();
    }

    private static String firstSentence(String message) {
        if (message.isEmpty()) {
            return "the statement is not valid SQL";
        }
        int cut = message.indexOf('\n');
        String first = cut < 0 ? message : message.substring(0, cut);
        first = first.strip();
        return first.isEmpty() ? "the statement is not valid SQL" : first;
    }

    private static String truncate(String message) {
        return message.length() <= MAX_SYNTAX_MESSAGE_LENGTH
                ? message
                : message.substring(0, MAX_SYNTAX_MESSAGE_LENGTH - 3) + "...";
    }
    /**
     * Convenience for callers that only need the verdict (tests, future callers): validates as
     * {@link #validatedStatement(String)} and discards the returned text.
     */
    public static void checkReadOnly(String sql) {
        validatedStatement(sql);
    }

    /** Removes trailing {@code ;} and whitespace — a statement terminator, not a stack. */
    private static String stripTrailingSemicolon(String sql) {
        int end = sql.length();
        while (end > 0 && (sql.charAt(end - 1) == ';' || Character.isWhitespace(sql.charAt(end - 1)))) {
            end--;
        }
        return sql.substring(0, end);
    }

    /**
     * Walks the raw text once, tracking quotes ({@code '}, {@code "}, MySQL {@code `} — saiku#2522,
     * so a quoted identifier cannot hide a comment opener) and comments, and produces the stripped
     * text plus the constructs that would let the engine execute something a parse cannot vouch
     * for. {@code --} comments end at {@code \r}, {@code \n} or EOF — the earliest place any
     * shipped engine ends one — never later, so the stripped text contains every character an
     * engine could treat as code.
     */
    private static ScanResult scanRaw(String sql) {
        StringBuilder stripped = new StringBuilder();
        boolean jdbcEscape = false;
        boolean executableComment = false;
        boolean crTerminatedComment = false;
        boolean stacked = false;
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inBacktick = false;
        boolean pastTerminator = false;
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (inSingleQuote) {
                stripped.append(c);
                if (c == '\'') {
                    inSingleQuote = false;
                }
                i++;
                continue;
            }
            if (inDoubleQuote) {
                stripped.append(c);
                if (c == '"') {
                    inDoubleQuote = false;
                }
                i++;
                continue;
            }
            if (inBacktick) {
                stripped.append(c);
                if (c == '`') {
                    inBacktick = false;
                }
                i++;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                i += 2;
                while (i < n && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') {
                    i++;
                }
                if (i < n && sql.charAt(i) == '\r' && (i + 1 >= n || sql.charAt(i + 1) != '\n')) {
                    crTerminatedComment = true;
                }
                stripped.append(' ');
                i++;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                if (isExecutableConditionalComment(sql, i)) {
                    executableComment = true;
                }
                i += 2;
                while (i + 1 < n && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(i + 2, n);
                stripped.append(' ');
                continue;
            }
            stripped.append(c);
            if (c == '\'') {
                inSingleQuote = true;
                if (pastTerminator) {
                    stacked = true;
                }
            } else if (c == '"') {
                inDoubleQuote = true;
                if (pastTerminator) {
                    stacked = true;
                }
            } else if (c == '`') {
                inBacktick = true;
                if (pastTerminator) {
                    stacked = true;
                }
            } else if (c == ';') {
                pastTerminator = true;
            } else if (c == '{') {
                jdbcEscape = true;
            } else if (pastTerminator && !Character.isWhitespace(c)) {
                stacked = true;
            }
            i++;
        }
        boolean unbalancedQuote = inSingleQuote || inDoubleQuote || inBacktick;
        return new ScanResult(
                stripped.toString(), jdbcEscape, executableComment, crTerminatedComment, stacked, unbalancedQuote);
    }

    /**
     * Whether the {@code /*} at {@code pos} opens a comment MySQL/MariaDB would EXECUTE: {@code
     * /*!…}, {@code /*NNNNN…} (five digits) or MariaDB's {@code /*M!…}. Calcite skips all of these
     * as comments; the engine does not.
     */
    private static boolean isExecutableConditionalComment(String sql, int pos) {
        int j = pos + 2;
        if (j >= sql.length()) {
            return false;
        }
        if (sql.charAt(j) == '+') {
            return false; // optimizer hint: a comment everywhere
        }
        if (sql.startsWith("M!", j)) {
            return true;
        }
        return sql.charAt(j) == '!' || Character.isDigit(sql.charAt(j));
    }

    /**
     * Parse under the standard (double-quote) grammar first, then under MySQL backtick quoting —
     * the two identifier-quote styles are mutually exclusive in a single parser config, and a
     * statement using both is rejected rather than guessed at. When neither grammar accepts the
     * statement the STANDARD grammar's exception is returned (saiku#2598): it is the mainstream
     * error, so its position and reason are the ones the caller sees.
     */
    private static ParseResult parse(String sql) {
        try {
            return new ParseResult(
                    SqlParser.create(sql, SqlParser.Config.DEFAULT).parseStmt(), null);
        } catch (SqlParseException standard) {
            try {
                return new ParseResult(SqlParser.create(sql, BACKTICK_CONFIG).parseStmt(), standard);
            } catch (SqlParseException backtick) {
                return new ParseResult(null, standard);
            }
        }
    }

    /**
     * Walks the whole parse tree: any DML/DDL node or known side-effecting function rejects the
     * statement, no matter how deeply it is nested (CTE bodies, subqueries, table functions).
     */
    private static void checkTree(SqlNode node) {
        if (node == null) {
            return;
        }
        if (node instanceof SqlNodeList list) {
            for (SqlNode item : list) {
                checkTree(item);
            }
            return;
        }
        if (node instanceof SqlCall call) {
            if (FORBIDDEN_KINDS.contains(call.getKind())) {
                throw new IllegalArgumentException(
                        "Only read-only queries are allowed here; the statement modifies data");
            }
            if (isForbiddenFunction(call)) {
                throw new IllegalArgumentException(
                        "Only read-only queries are allowed here; the statement uses a function that "
                                + "reads or writes outside the database");
            }
            if (call.getKind() == SqlKind.COLLECTION_TABLE) {
                checkTableFunction(call.operand(0));
            }
            for (SqlNode operand : call.getOperandList()) {
                checkTree(operand);
            }
        }
        // SqlIdentifier, SqlLiteral, SqlDataTypeSpec, SqlDynamicParam: leaves — nothing inside them
        // can execute.
    }

    private static boolean isForbiddenFunction(SqlCall call) {
        if (!(call.getOperator() instanceof SqlFunction function)) {
            return false;
        }
        SqlIdentifier name = function.getNameAsId();
        return name.names.stream()
                .map(part -> part.toUpperCase(Locale.ROOT))
                .anyMatch(part -> FORBIDDEN_FUNCTIONS.contains(part)
                        || (!HARMLESS_PG_FUNCTIONS.contains(part)
                                && FORBIDDEN_PREFIXES.stream().anyMatch(part::startsWith)));
    }

    /** saiku#2780: every engine has table functions of its own that read files or other servers. */
    private static void checkTableFunction(SqlNode node) {
        SqlNode source = node;
        while (source instanceof SqlCall call && call.getKind() == SqlKind.AS) {
            source = call.operand(0);
        }
        if (source instanceof SqlCall call && call.getOperator() instanceof SqlFunction function) {
            String name = function.getName().toUpperCase(Locale.ROOT);
            if (!TABLE_FUNCTIONS.contains(name)) {
                throw new IllegalArgumentException("The function " + elide(name, MAX_ECHOED_TOKEN_LENGTH)
                        + " is not allowed in FROM in the SQL workbench");
            }
        }
    }

    private static String firstWord(String sql) {
        int i = 0;
        int n = sql.length();
        while (i < n && (Character.isWhitespace(sql.charAt(i)) || sql.charAt(i) == '(')) {
            i++;
        }
        int start = i;
        while (i < n && Character.isLetter(sql.charAt(i))) {
            i++;
        }
        return sql.substring(start, i);
    }
}
