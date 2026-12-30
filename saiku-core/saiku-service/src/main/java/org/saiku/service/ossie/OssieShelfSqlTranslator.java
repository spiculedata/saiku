/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.saiku.olap.query2.OssieQueryModel;
import org.saiku.service.util.exception.SaikuAccessDeniedException;
import org.saiku.service.util.exception.SaikuValidationException;

/**
 * Translate an {@link OssieQueryModel} shelf-state payload into the SQL string that the
 * Calcite-backed Ossie adapter executes. Intentionally simple — the auto-join rule already
 * shipped in {@code saiku-sql} handles cross-dataset joins, so we can list every needed dataset
 * in the {@code FROM} clause as a Cartesian and the planner injects the join predicates.
 *
 * <p>Emitted shape (illustrative):
 *
 * <pre>{@code
 * SELECT
 *   "customers"."region" AS "customers.region",
 *   SUM("orders"."amount") AS "revenue"
 * FROM "SALES"."orders", "SALES"."customers"
 * WHERE "customers"."region" = 'NA'
 * GROUP BY "customers"."region"
 * ORDER BY "customers"."region" ASC
 * LIMIT 100
 * }</pre>
 *
 * <p>Cross-dataset joins: the auto-join rule adds e.g. {@code "orders"."customer_id" =
 * "customers"."id"} at plan time from the Ossie relationship declaration. The translator only
 * has to name the datasets; no join syntax in the emitted SQL.
 */
public final class OssieShelfSqlTranslator {

    /**
     * Convenience overload equivalent to an anonymous caller holding zero granted authorities:
     * denied on any field/metric with a non-empty {@code allow} list, unaffected by row
     * predicates or {@code deny} lists (both are role-scoped, so an empty role set never
     * matches one). Semantic models with no {@code saiku.roles} configured behave exactly as
     * before saiku#1393.
     */
    public String translate(OssieQueryModel model, OssieModelDto semantic) {
        return translate(model, semantic, Set.of());
    }

    /**
     * Translate {@code model} into SQL, scoped to {@code callerRoles} (saiku#1393). Beyond the
     * unscoped {@link #translate(OssieQueryModel, OssieModelDto)}, this:
     *
     * <ol>
     *   <li>Rejects (via {@link SaikuAccessDeniedException}) a shelf state that references a
     *       field/metric every one of the caller's roles denies.
     *   <li>Rejects (via {@link SaikuValidationException}, saiku#2526) any shelf identifier that
     *       does not resolve to a field or metric of the model — a name that used to fall
     *       through as a quoted physical column, which let a caller denied a semantic field read
     *       its physical column instead.
     *   <li>Injects each referenced dataset's role-matched row predicates as extra WHERE
     *       conjunctions, ORed together per dataset and ANDed with the shelf's own filters.
     *   <li>Extends row-level security across relationships (saiku#2702): a dataset that carries
     *       caller-matched row predicates constrains the query even when the shelf never names it,
     *       applied as a semi-join — {@code <fk> IN (SELECT <key> FROM <restricted> WHERE
     *       <window>)}, nested along the relationship path — so fact rows are filtered without
     *       their multiplicity changing (a plain join would multiply SUM/COUNT across one-to-many
     *       hops). A restricted dataset with no relationship path to the query denies the query
     *       rather than letting the restriction silently lapse.
     * </ol>
     */
    public String translate(OssieQueryModel model, OssieModelDto semantic, Set<String> callerRoles) {
        return translate(model, semantic, callerRoles, true, OssieColumnTypes.NONE);
    }

    /**
     * As {@link #translate(OssieQueryModel, OssieModelDto, Set)}, but aware of the warehouse
     * dialect (saiku#2319). Calcite pushes filters down and re-emits string literals through the
     * warehouse dialect, which only doubles single quotes; on a backslash-escaping engine (MySQL,
     * MariaDB, ...) a filter value containing a backslash could therefore break out of its
     * literal. Such values are refused with {@link IllegalArgumentException} unless
     * {@code warehouseJdbcUrl} names an engine known to treat the backslash literally (see {@link
     * WarehouseSqlDialect}). A null/unknown URL fails closed.
     */
    public String translate(
            OssieQueryModel model, OssieModelDto semantic, Set<String> callerRoles, String warehouseJdbcUrl) {
        return translate(model, semantic, callerRoles, warehouseJdbcUrl, OssieColumnTypes.NONE);
    }

    /**
     * As {@link #translate(OssieQueryModel, OssieModelDto, Set, String)}, typing the filter
     * literals of fields the model declares no datatype for from {@code columnTypes} — the live
     * connection's column types (saiku#2730).
     */
    public String translate(
            OssieQueryModel model,
            OssieModelDto semantic,
            Set<String> callerRoles,
            String warehouseJdbcUrl,
            OssieColumnTypes columnTypes) {
        return translate(
                model,
                semantic,
                callerRoles,
                WarehouseSqlDialect.backslashIsLiteralData(warehouseJdbcUrl),
                columnTypes == null ? OssieColumnTypes.NONE : columnTypes);
    }

    private String translate(
            OssieQueryModel model,
            OssieModelDto semantic,
            Set<String> callerRoles,
            boolean backslashIsData,
            OssieColumnTypes columnTypes) {
        if (semantic == null) throw new IllegalStateException("Ossie semantic model is required");
        String schema = semantic.getName();
        OssieRoleContext roleContext = OssieRoleContext.resolve(callerRoles, semantic);
        roleContext.assertShelfVisible(model);

        // --- collect referenced datasets ---
        Set<String> datasets = new LinkedHashSet<>();
        datasets.add(model.getFactDataset());
        for (OssieQueryModel.FieldRef f : model.getRows()) datasets.add(f.getDataset());
        for (OssieQueryModel.FieldRef f : model.getColumns()) datasets.add(f.getDataset());
        for (OssieQueryModel.FilterExpr f : model.getFilters()) {
            datasets.add(f.getDataset() == null ? roleContext.resolveUnqualifiedField(f.getField()) : f.getDataset());
        }
        for (OssieQueryModel.SortRef s : model.getSorts()) {
            if (s.getDataset() != null) datasets.add(s.getDataset());
        }

        // saiku#2702 — row-level security holds even when the shelf never names the restricted
        // dataset: a caller could otherwise aggregate the unrestricted warehouse by simply leaving
        // the restricted dataset off the shelf. The restriction is applied as a SEMI-JOIN: the
        // query's dataset that anchors the relationship path gets
        // `<fk> IN (SELECT <key> FROM <restricted> WHERE <window>)` as an extra WHERE
        // conjunction (nested for multi-hop paths), so the restricted rows filter the facts
        // WITHOUT changing their multiplicity — a plain join would multiply SUM/COUNT across
        // one-to-many hops (saiku#2702 review). A restricted dataset with no relationship path
        // to the query cannot constrain the rows it would have filtered: that is a denial (fail-
        // closed), never a silent drop of the restriction.
        List<String> semiJoins = restrictedSemiJoins(datasets, semantic, roleContext);

        // --- SELECT ---
        List<String> selectCols = new ArrayList<>();
        List<String> groupByCols = new ArrayList<>();
        for (OssieQueryModel.FieldRef f : model.getRows()) {
            String qref = qualifiedField(f, semantic);
            selectCols.add(qref + " AS " + quoteAlias(f.getDataset() + "." + f.getField()));
            groupByCols.add(qref);
        }
        for (OssieQueryModel.FieldRef f : model.getColumns()) {
            String qref = qualifiedField(f, semantic);
            selectCols.add(qref + " AS " + quoteAlias(f.getDataset() + "." + f.getField()));
            groupByCols.add(qref);
        }
        for (OssieQueryModel.MetricRef v : model.getValues()) {
            String expr = lookupMetricExpression(semantic, v.getMetric());
            String override = v.getAggregation();
            if (override != null && !override.isBlank()) {
                expr = swapAggregation(expr, override.toUpperCase());
            }
            selectCols.add(expr + " AS " + quoteAlias(v.getMetric()));
        }
        if (selectCols.isEmpty()) throw new IllegalArgumentException("OssieQueryModel has no columns to select");

        StringBuilder sql = new StringBuilder();
        sql.append("SELECT ").append(String.join(", ", selectCols));

        // --- FROM ---
        // Emit datasets unqualified — Calcite's defaultSchema (set to the Ossie model
        // name in the connect JSON) resolves them. We tried schema-qualifying earlier
        // ("Pharma"."fact_pharma") but Calcite reports "Object 'Pharma' not found" even
        // though the schema is registered by that name; probable interaction with the
        // caseSensitive=false connect flag. For single-schema-per-connection (the MVP
        // one-model-per-datasource shape) the unqualified form always resolves. If we
        // ever wire cross-schema queries the qualifier will need to come back with a
        // different case-handling story.
        List<String> fromRefs = new ArrayList<>();
        for (String ds : datasets) fromRefs.add(quoteRef(ds));
        sql.append(" FROM ").append(String.join(", ", fromRefs));
        // schema is currently unreferenced but kept for the follow-up. Silence "unused".
        if (schema == null) throw new IllegalStateException("schema null after guard");

        // --- WHERE ---
        List<String> whereClauses = new ArrayList<>();
        for (OssieQueryModel.FilterExpr f : model.getFilters()) {
            whereClauses.add(filterToSql(f, semantic, roleContext, backslashIsData, columnTypes));
        }
        // saiku#1393 — row-level security: every referenced dataset's role-matched predicates,
        // ORed together per dataset (each role the caller holds opens its own access window),
        // ANDed in as extra conjunctions alongside the shelf's own filters.
        for (String ds : datasets) {
            List<String> rowPredicates = roleContext.rowPredicatesFor(ds);
            if (rowPredicates.isEmpty()) continue;
            whereClauses.add(combinedRowPredicates(rowPredicates));
        }
        // saiku#2702 — the semi-join windows for restricted datasets the shelf never names.
        whereClauses.addAll(semiJoins);
        if (!whereClauses.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", whereClauses));
        }

        // --- GROUP BY (only when values are present — otherwise it's a rowset) ---
        if (!model.getValues().isEmpty() && !groupByCols.isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", groupByCols));
        }

        // --- ORDER BY ---
        if (!model.getSorts().isEmpty()) {
            List<String> orderCols = new ArrayList<>();
            for (OssieQueryModel.SortRef s : model.getSorts()) {
                String ref;
                if (s.getMetric() != null && !s.getMetric().isBlank()) {
                    // Aggregate columns can be referenced by alias in ORDER BY (Calcite handles this).
                    ref = quoteRef(s.getMetric());
                } else {
                    String colExpr = lookupFieldExpression(semantic, s.getDataset(), s.getField());
                    String col = (colExpr != null && !colExpr.isBlank()) ? quoteRef(colExpr) : quoteRef(s.getField());
                    ref = quoteRef(s.getDataset()) + "." + col;
                }
                orderCols.add(ref + " " + normalizedDirection(s.getDirection()));
            }
            sql.append(" ORDER BY ").append(String.join(", ", orderCols));
        }

        if (model.getLimit() != null && model.getLimit() > 0) {
            sql.append(" LIMIT ").append(model.getLimit());
        }

        return sql.toString();
    }

    /** Datasets match case-insensitively everywhere ({@code rowPredicatesFor}/{@code findDataset} are
     *  equalsIgnoreCase), so relationship and shelf lookups normalise through this — a shelf naming
     *  {@code Geography} against {@code geography} must not add the table twice (saiku#2702 review). */
    private static String norm(String name) {
        return name == null ? "" : name.toLowerCase(java.util.Locale.ROOT);
    }

    /** OR-combined role predicates for one dataset, or the empty string when the caller has none. */
    private static String combinedRowPredicates(List<String> rowPredicates) {
        if (rowPredicates.isEmpty()) return "";
        return rowPredicates.size() == 1 ? rowPredicates.get(0) : "(" + String.join(" OR ", rowPredicates) + ")";
    }

    /**
     * Builds the semi-join WHERE conjunctions that extend row-level security to restricted
     * datasets the shelf never names (saiku#2702). For each such dataset a relationship path to
     * the query's datasets is found (BFS over the model's relationships), and the restriction is
     * applied as <b>semi-joins</b> — {@code <fk> IN (SELECT <key> FROM <restricted> WHERE
     * <window>)}, nested along the path for multi-hop reach — NOT as extra FROM tables: a plain
     * join multiplies fact rows across one-to-many hops and silently inflates SUM/COUNT for the
     * restricted caller, while a semi-join filters the fact rows without changing their
     * multiplicity (saiku#2702 review). Restricted datasets already named on the shelf are left
     * to the normal predicate loop. A caller-matched restricted dataset with no relationship path
     * to the query cannot constrain the rows it would have filtered, so the query is refused with
     * {@link SaikuAccessDeniedException} — for row-level security an unenforceable restriction
     * denies rather than silently applying to nothing.
     *
     * @return one WHERE conjunction per unshelfed restricted dataset (empty when none apply)
     */
    private List<String> restrictedSemiJoins(
            Set<String> datasets, OssieModelDto semantic, OssieRoleContext roleContext) {
        List<String> semiJoins = new ArrayList<>();
        List<OssieModelDto.Dataset> modelDatasets = semantic.getDatasets();
        if (modelDatasets == null) return semiJoins;
        List<OssieModelDto.Relationship> relationships = semantic.getRelationships();
        // Undirected adjacency over normalised names; each entry keeps the declaring relationship
        // so the hop's column pair can be read back in either direction.
        Map<String, List<OssieModelDto.Relationship>> adjacency = new HashMap<>();
        if (relationships != null) {
            for (OssieModelDto.Relationship r : relationships) {
                if (r.getFrom() == null || r.getTo() == null) continue;
                adjacency
                        .computeIfAbsent(norm(r.getFrom()), k -> new ArrayList<>())
                        .add(r);
                adjacency
                        .computeIfAbsent(norm(r.getTo()), k -> new ArrayList<>())
                        .add(r);
            }
        }
        // The shelf's datasets, normalised → as written on the shelf (the spelling the main
        // query's FROM/aliases use).
        Map<String, String> shelfByNorm = new HashMap<>();
        for (String ds : datasets) {
            if (ds != null) shelfByNorm.putIfAbsent(norm(ds), ds);
        }
        // Canonical spelling of every declared dataset, by normalised name.
        Map<String, String> canonicalByNorm = new HashMap<>();
        for (OssieModelDto.Dataset ds : modelDatasets) {
            if (ds.getName() != null) canonicalByNorm.putIfAbsent(norm(ds.getName()), ds.getName());
        }
        for (OssieModelDto.Dataset ds : modelDatasets) {
            if (ds.getName() == null || shelfByNorm.containsKey(norm(ds.getName()))) continue;
            if (roleContext.rowPredicatesFor(ds.getName()).isEmpty()) continue;
            semiJoins.add(semiJoinFor(ds.getName(), shelfByNorm, canonicalByNorm, adjacency, roleContext, semantic));
        }
        return semiJoins;
    }

    /**
     * Builds one semi-join conjunction for the restricted dataset {@code restrictedName} along
     * the (BFS) relationship path from the shelf's datasets. Denies when no path exists.
     */
    private String semiJoinFor(
            String restrictedName,
            Map<String, String> shelfByNorm,
            Map<String, String> canonicalByNorm,
            Map<String, List<OssieModelDto.Relationship>> adjacency,
            OssieRoleContext roleContext,
            OssieModelDto semantic) {
        // BFS from the shelf's datasets over the (undirected, normalised) relationship graph,
        // recording parents so the full path to the restricted dataset can be walked back.
        Map<String, String> parents = new HashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        for (String start : shelfByNorm.keySet()) {
            parents.put(start, null);
            queue.add(start);
        }
        String target = norm(restrictedName);
        String found = null;
        while (!queue.isEmpty() && found == null) {
            String current = queue.poll();
            for (OssieModelDto.Relationship r : adjacency.getOrDefault(current, List.of())) {
                String other = norm(r.getFrom()).equals(current) ? norm(r.getTo()) : norm(r.getFrom());
                if (parents.containsKey(other)) continue;
                parents.put(other, current);
                if (other.equals(target)) {
                    found = other;
                    break;
                }
                queue.add(other);
            }
        }
        if (found == null) {
            throw new SaikuAccessDeniedException("Access denied: row-level security for dataset '"
                    + restrictedName
                    + "' cannot be enforced because it has no relationship path to the queried"
                    + " datasets of model '"
                    + (semantic.getName() == null ? "?" : semantic.getName())
                    + "'");
        }
        // Walk the path root → … → restricted and record each hop's column pair (outer side /
        // inner side) and each node's canonical spelling.
        List<String> path = new ArrayList<>();
        for (String n = found; n != null; n = parents.get(n)) path.add(0, n);
        String[] spelling = new String[path.size()];
        List<List<String>> colUp = new ArrayList<>(); // node's column(s) toward the root
        List<List<String>> colDown = new ArrayList<>(); // node's column(s) toward the restricted side
        for (int i = 0; i < path.size(); i++) {
            spelling[i] = i == 0 ? shelfByNorm.get(path.get(i)) : canonicalByNorm.get(path.get(i));
            colUp.add(null);
            colDown.add(null);
        }
        for (int i = 1; i < path.size(); i++) {
            OssieModelDto.Relationship r = relationshipBetween(path.get(i - 1), path.get(i), adjacency);
            List<String> outerCols;
            List<String> innerCols;
            if (norm(r.getFrom()).equals(path.get(i - 1))) {
                outerCols = r.getFromColumns();
                innerCols = r.getToColumns();
            } else {
                outerCols = r.getToColumns();
                innerCols = r.getFromColumns();
            }
            colDown.set(i - 1, outerCols == null ? List.of() : outerCols);
            colUp.set(i, innerCols == null ? List.of() : innerCols);
        }
        // Compose outward from the restricted dataset: the innermost subquery selects the
        // restricted side's key and carries its window; each intermediate hop adds its own row
        // predicates (if any) ANDed with a nested IN over the inner subquery. Multi-column keys
        // compose as tuple INs.
        int k = path.size() - 1;
        String sub = "SELECT " + columnList(colUp.get(k))
                + " FROM " + quoteRef(spelling[k])
                + whereOf(roleContext, spelling[k]);
        for (int i = k - 1; i >= 1; i--) {
            String inClause = tupleIn(colDown.get(i), sub);
            String preds = combinedRowPredicates(roleContext.rowPredicatesFor(spelling[i]));
            String where = preds.isEmpty() ? inClause : preds + " AND " + inClause;
            sub = "SELECT " + columnList(colUp.get(i)) + " FROM " + quoteRef(spelling[i]) + " WHERE " + where;
        }
        // The outermost predicate constrains the shelf-named dataset the path enters through —
        // the fact rows, qualified by the spelling the main query's FROM uses.
        String qualified = colDown.get(0).stream()
                .map(c -> quoteRef(spelling[0]) + "." + quoteRef(c))
                .collect(java.util.stream.Collectors.joining(", "));
        String lhs = colDown.get(0).size() == 1 ? qualified : "(" + qualified + ")";
        return lhs + " IN (" + sub + ")";
    }

    /** The WHERE clause carrying a dataset's own role predicates (empty when none). */
    private String whereOf(OssieRoleContext roleContext, String canonicalName) {
        String preds = combinedRowPredicates(roleContext.rowPredicatesFor(canonicalName));
        return preds.isEmpty() ? "" : " WHERE " + preds;
    }

    /**
     * Comma-joined quoted column list for a semi-join subquery's SELECT. Never parenthesised:
     * {@code SELECT (a, b)} selects one row-valued column, which would not match the tuple
     * left-hand side of {@code (x, y) IN (SELECT a, b …)}.
     */
    private String columnList(List<String> columns) {
        return String.join(", ", columns.stream().map(this::quoteRef).toList());
    }

    /** {@code <outerCols> IN (<subquery>)}, as a tuple IN when the key has more than one column. */
    private String tupleIn(List<String> outerCols, String subquery) {
        String joined = String.join(", ", outerCols.stream().map(this::quoteRef).toList());
        String lhs = outerCols.size() == 1 ? joined : "(" + joined + ")";
        return lhs + " IN (" + subquery + ")";
    }

    /** The relationship directly connecting two normalised dataset names, or null. */
    private OssieModelDto.Relationship relationshipBetween(
            String a, String b, Map<String, List<OssieModelDto.Relationship>> adjacency) {
        for (OssieModelDto.Relationship r : adjacency.getOrDefault(a, List.of())) {
            String other = norm(r.getFrom()).equals(a) ? norm(r.getTo()) : norm(r.getFrom());
            if (other.equals(b)) return r;
        }
        return null;
    }

    /** The aggregation function names the workbench UI's picker exposes. */
    private static final java.util.Set<String> KNOWN_AGGS = java.util.Set.of("SUM", "AVG", "MIN", "MAX", "COUNT");

    /**
     * Regex matching a simple {@code AGG(expr)} outer wrapper on a metric expression.
     * Captures group 1 = the aggregation function name; group 2 = everything between the
     * outermost parens. Doesn't handle nested aggregates in the outer position — those
     * expressions bypass the override and stay as-declared in the YAML.
     */
    private static final java.util.regex.Pattern OUTER_AGG =
            java.util.regex.Pattern.compile("^\\s*(SUM|AVG|MIN|MAX|COUNT)\\s*\\((.*)\\)\\s*$");

    /**
     * Rewrite the outer aggregation function on a metric expression. Only fires when the
     * expression looks like {@code AGG(...)} at the top level AND the override is one of
     * the known aggregations; otherwise the expression is returned unchanged (silent
     * pass-through, no exception — so weird expressions like {@code SUM(x) + SUM(y)} keep
     * working with their declared aggregation).
     */
    static String swapAggregation(String expr, String override) {
        if (expr == null || override == null || !KNOWN_AGGS.contains(override)) return expr;
        java.util.regex.Matcher m = OUTER_AGG.matcher(expr);
        if (!m.matches()) return expr;
        String inner = m.group(2);
        // Fast sanity check on balanced parens so we don't rewrite something like
        //   SUM(x) + AVG(y)
        // which the outer regex would greedily consume up to the last close-paren.
        int depth = 0;
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth < 0) return expr;
            }
        }
        if (depth != 0) return expr;
        // Only COUNT accepts `*` as its argument in ANSI SQL — SUM(*), AVG(*), MIN(*),
        // MAX(*) are all parse errors. If the declared metric is COUNT(*) and the
        // override isn't COUNT, don't rewrite: preserve the declared aggregation rather
        // than emit broken SQL. Caught by OssieFuzzIT combinatorial pass 2026-07-08.
        if ("*".equals(inner.trim()) && !"COUNT".equals(override)) return expr;
        return override + "(" + inner + ")";
    }

    /**
     * Resolve a shelf {@link OssieQueryModel.FieldRef} to its qualified SQL expression.
     *
     * <p>When the model declares an SQL expression on the field (the portable {@code sql} of a
     * 0.3.0.dev0 document, else its ANSI_SQL dialect entry; see {@link OssieExpressions}), we use
     * it — this covers
     * converters like the dbt/MetricFlow bridge that give fields agent-friendly names
     * ({@code customer_country}) mapped to raw columns ({@code COUNTRY}). When no expression
     * is declared, fall back to the field's name itself; that's the shape our Pharma / TPCDS /
     * Flights demo YAMLs use where the field name IS the underlying column.
     */
    private String qualifiedField(OssieQueryModel.FieldRef f, OssieModelDto semantic) {
        if (f.getDataset() == null || f.getField() == null) {
            throw new IllegalArgumentException("FieldRef requires both dataset and field");
        }
        String columnExpr = lookupFieldExpression(semantic, f.getDataset(), f.getField());
        String col = (columnExpr != null && !columnExpr.isBlank()) ? quoteRef(columnExpr) : quoteRef(f.getField());
        return quoteRef(f.getDataset()) + "." + col;
    }

    /** Walk the semantic model for a field's SQL expression. Returns null when absent. */
    private String lookupFieldExpression(OssieModelDto semantic, String datasetName, String fieldName) {
        OssieModelDto.Field field = lookupField(semantic, datasetName, fieldName);
        return field == null ? null : field.getExpression();
    }

    /** Find a field in the semantic model (case-insensitive). Returns null when absent. */
    private static OssieModelDto.Field lookupField(OssieModelDto semantic, String datasetName, String fieldName) {
        if (semantic == null || datasetName == null || fieldName == null) return null;
        for (OssieModelDto.Dataset ds : semantic.getDatasets()) {
            if (!datasetName.equalsIgnoreCase(ds.getName())) continue;
            for (OssieModelDto.Field field : ds.getFields()) {
                if (fieldName.equalsIgnoreCase(field.getName())) {
                    return field;
                }
            }
        }
        return null;
    }

    /**
     * Look up the ANSI SQL expression the metric maps to. Falls back to referencing the metric by
     * name as a table {@code "<metric>"} on the assumption that the Calcite adapter has exposed
     * the metric as a view; that path only works when the SQL has a single value and no
     * dimensions, so realistic queries need a real expression. An unknown metric is a typed
     * validation error (saiku#2526) — {@code assertShelfVisible} normally rejects it first; this
     * is the defence-in-depth backstop for direct callers of the resolver.
     */
    private String lookupMetricExpression(OssieModelDto semantic, String metricName) {
        for (OssieModelDto.Metric m : semantic.getMetrics()) {
            if (metricName.equals(m.getName())) {
                if (m.getExpression() != null && !m.getExpression().isBlank()) return m.getExpression();
                throw new IllegalStateException(
                        "Ossie metric '" + metricName + "' has no ANSI SQL expression declared in the model");
            }
        }
        throw new SaikuValidationException(
                "Unknown metric '" + metricName + "' in semantic model '" + semantic.getName() + "'");
    }

    private String filterToSql(
            OssieQueryModel.FilterExpr f,
            OssieModelDto semantic,
            OssieRoleContext roleContext,
            boolean backslashIsData,
            OssieColumnTypes columnTypes) {
        String dataset = f.getDataset() == null ? roleContext.resolveUnqualifiedField(f.getField()) : f.getDataset();
        OssieModelDto.Field field = lookupField(semantic, dataset, f.getField());
        String colExpr = field == null ? null : field.getExpression();
        String colName = (colExpr != null && !colExpr.isBlank()) ? colExpr : f.getField();
        String col = quoteRef(dataset) + "." + quoteRef(colName);
        LiteralType type = LiteralType.of(field, f.getField(), columnTypes.sqlType(dataset, colName), backslashIsData);
        String op = f.getOp() == null ? "EQ" : f.getOp().toUpperCase();
        switch (op) {
            case "EQ":
                return col + " = " + type.literal(f.getValue());
            case "NEQ":
                return col + " <> " + type.literal(f.getValue());
            case "LT":
                return col + " < " + type.literal(f.getValue());
            case "LTE":
                return col + " <= " + type.literal(f.getValue());
            case "GT":
                return col + " > " + type.literal(f.getValue());
            case "GTE":
                return col + " >= " + type.literal(f.getValue());
            case "IN": {
                if (f.getValues().isEmpty()) {
                    // Empty IN would break the SQL parser — synthesize the trivially-false predicate
                    // so the caller sees zero rows rather than a parse error.
                    return "1 = 0";
                }
                List<String> lits = new ArrayList<>();
                for (String v : f.getValues()) lits.add(type.literal(v));
                return col + " IN (" + String.join(", ", lits) + ")";
            }
            case "BETWEEN": {
                if (f.getValues().size() < 2) {
                    throw new IllegalArgumentException("BETWEEN filter requires two values");
                }
                return col + " BETWEEN " + type.literal(f.getValues().get(0)) + " AND "
                        + type.literal(f.getValues().get(1));
            }
            case "IS_NULL":
                return col + " IS NULL";
            case "IS_NOT_NULL":
                return col + " IS NOT NULL";
            default:
                throw new IllegalArgumentException("Unsupported filter op: " + f.getOp());
        }
    }

    /** Ossie {@code datatype} values whose filter literals are emitted as bare numbers (saiku#2730). */
    private static final Set<String> NUMERIC_DATATYPES = Set.of("integer", "decimal", "float");

    /** {@link java.sql.Types} codes of numeric columns: their filter literals are emitted as bare numbers. */
    private static final Set<Integer> NUMERIC_SQL_TYPES = Set.of(
            java.sql.Types.TINYINT,
            java.sql.Types.SMALLINT,
            java.sql.Types.INTEGER,
            java.sql.Types.BIGINT,
            java.sql.Types.DECIMAL,
            java.sql.Types.NUMERIC,
            java.sql.Types.REAL,
            java.sql.Types.FLOAT,
            java.sql.Types.DOUBLE);

    /** An optionally signed decimal number, optionally with an exponent. Nothing else is emitted bare. */
    private static final java.util.regex.Pattern NUMBER =
            java.util.regex.Pattern.compile("-?\\d+(\\.\\d+)?([eE][-+]?\\d+)?");

    /**
     * How a filter's values are encoded for one field (saiku#2730). The literal's type follows the
     * field's type, never the value's shape. Guessing from the shape turned {@code code = '007'}
     * into {@code code = 007}, which matches {@code '7'} on MySQL and makes Calcite cast the text
     * column to INTEGER elsewhere.
     *
     * <ol>
     *   <li>A datatype declared in the model wins: Integer, Decimal or Float emit a bare number
     *       (the value must be one); any other declared datatype is a quoted string.
     *   <li>Otherwise the warehouse column's actual SQL type decides: a numeric column emits a
     *       bare number (fractions included, compared numerically); text, date/time, boolean and
     *       other columns get a quoted string, which Calcite coerces to the column's type.
     *   <li>When neither is known, the value is quoted.
     * </ol>
     */
    private record LiteralType(String fieldName, boolean numeric, boolean backslashIsData) {

        static LiteralType of(
                OssieModelDto.Field field, String fieldName, Integer columnSqlType, boolean backslashIsData) {
            String datatype = field == null ? null : field.getDatatype();
            boolean numeric = datatype != null && !datatype.isBlank()
                    ? NUMERIC_DATATYPES.contains(datatype.trim().toLowerCase(Locale.ROOT))
                    : columnSqlType != null && NUMERIC_SQL_TYPES.contains(columnSqlType);
            return new LiteralType(fieldName, numeric, backslashIsData);
        }

        /**
         * Encode one value. NULL passes through as the SQL keyword — a null on the wire becomes a
         * plain equality with the SQL literal, which is deliberately incorrect (SQL requires
         * {@code IS NULL}); operators that genuinely mean "check for null" should use
         * {@code IS_NULL}/{@code IS_NOT_NULL} ops. Strings get single-quoted with any embedded
         * quote doubled per SQL standard.
         */
        String literal(String v) {
            if (v == null) return "NULL";
            if (numeric) {
                if (!NUMBER.matcher(v).matches()) {
                    throw new IllegalArgumentException(
                            "Filter value for numeric field '" + fieldName + "' is not a number");
                }
                return v;
            }
            if (!backslashIsData && v.indexOf('\\') >= 0) {
                throw new IllegalArgumentException(
                        "Filter values containing a backslash are not supported on this warehouse"
                                + " (its SQL dialect treats backslash as an escape character; saiku#2319)");
            }
            return "'" + v.replace("'", "''") + "'";
        }
    }

    private String normalizedDirection(String dir) {
        if (dir != null && dir.equalsIgnoreCase("DESC")) return "DESC";
        return "ASC";
    }

    /**
     * Quote an identifier (schema, dataset, field) with double quotes and escape any embedded
     * double quotes per SQL standard. Calcite treats double-quoted identifiers as case-sensitive
     * but our connections open with {@code caseSensitive=false} so it's fine for the identifiers
     * to be quoted in whichever case the operator declared.
     */
    private String quoteRef(String ident) {
        if (ident == null) throw new IllegalArgumentException("identifier is null");
        return "\"" + ident.replace("\"", "\"\"") + "\"";
    }

    private String quoteAlias(String alias) {
        return quoteRef(alias);
    }
}
