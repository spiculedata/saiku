/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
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
     *       caller-matched row predicates is pulled into the FROM set along its relationship path
     *       even when the shelf never names it, so its window constrains the query; a restricted
     *       dataset with no relationship path to the query denies the query rather than letting
     *       the restriction silently lapse.
     * </ol>
     */
    public String translate(OssieQueryModel model, OssieModelDto semantic, Set<String> callerRoles) {
        return translate(model, semantic, callerRoles, true);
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
        return translate(model, semantic, callerRoles, WarehouseSqlDialect.backslashIsLiteralData(warehouseJdbcUrl));
    }

    private String translate(
            OssieQueryModel model, OssieModelDto semantic, Set<String> callerRoles, boolean backslashIsData) {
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
        // the restricted dataset off the shelf. Pull every dataset that carries caller-matched
        // predicates into the FROM set — along the relationship path that connects it to the
        // query's datasets, so the auto-join rule links it — and the predicate loop below ANDs its
        // window into the WHERE clause. A restricted dataset with no relationship path to the
        // query cannot be joined, so its predicate cannot be enforced: that is a denial (fail-
        // closed), never a silent drop of the restriction.
        addRestrictedJoinPaths(datasets, semantic, roleContext);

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
            whereClauses.add(filterToSql(f, semantic, roleContext, backslashIsData));
        }
        // saiku#1393 — row-level security: every referenced dataset's role-matched predicates,
        // ORed together per dataset (each role the caller holds opens its own access window),
        // ANDed in as extra conjunctions alongside the shelf's own filters.
        for (String ds : datasets) {
            List<String> rowPredicates = roleContext.rowPredicatesFor(ds);
            if (rowPredicates.isEmpty()) continue;
            String combined =
                    rowPredicates.size() == 1 ? rowPredicates.get(0) : "(" + String.join(" OR ", rowPredicates) + ")";
            whereClauses.add(combined);
        }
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

    /**
     * Extends {@code datasets} with every dataset that carries caller-matched row predicates and
     * can reach the query's datasets through the model's relationships, together with the
     * intermediate datasets on that path (so the auto-join rule can chain the join). Restricted
     * datasets already named on the shelf are left alone — their predicates are injected by the
     * normal loop. A caller-matched restricted dataset with no relationship path to the query
     * cannot constrain the rows it would have filtered, so the query is refused with {@link
     * SaikuAccessDeniedException} — for row-level security an unenforceable restriction denies
     * rather than silently applying to nothing (saiku#2702; a Cartesian product would corrupt,
     * not constrain).
     */
    private static void addRestrictedJoinPaths(
            Set<String> datasets, OssieModelDto semantic, OssieRoleContext roleContext) {
        List<OssieModelDto.Relationship> relationships = semantic.getRelationships();
        if (relationships == null || relationships.isEmpty()) {
            // No relationships at all: a restricted dataset can never be joined into the query,
            // so any caller-matched restriction outside the shelf is unenforceable.
            denyUnjoinableRestrictedDatasets(datasets, semantic, roleContext);
            return;
        }
        Map<String, Set<String>> adjacency = new HashMap<>();
        for (OssieModelDto.Relationship r : relationships) {
            if (r.getFrom() == null || r.getTo() == null) continue;
            adjacency.computeIfAbsent(r.getFrom(), k -> new HashSet<>()).add(r.getTo());
            adjacency.computeIfAbsent(r.getTo(), k -> new HashSet<>()).add(r.getFrom());
        }
        for (OssieModelDto.Dataset ds : semantic.getDatasets()) {
            if (ds.getName() == null || datasets.contains(ds.getName())) continue;
            if (roleContext.rowPredicatesFor(ds.getName()).isEmpty()) continue;
            // BFS from the query's datasets over the (undirected) relationship graph, recording
            // parents so the path to the restricted dataset can be added in full.
            Map<String, String> parents = new HashMap<>();
            Deque<String> queue = new ArrayDeque<>();
            for (String start : datasets) {
                parents.put(start, null);
                queue.add(start);
            }
            String found = null;
            while (!queue.isEmpty() && found == null) {
                String current = queue.poll();
                for (String next : adjacency.getOrDefault(current, Set.of())) {
                    if (parents.containsKey(next)) continue;
                    parents.put(next, current);
                    if (next.equals(ds.getName())) {
                        found = next;
                        break;
                    }
                    queue.add(next);
                }
            }
            if (found == null) {
                throw new SaikuAccessDeniedException("Access denied: row-level security for dataset '"
                        + ds.getName()
                        + "' cannot be enforced because it has no relationship path to the queried"
                        + " datasets of model '"
                        + (semantic.getName() == null ? "?" : semantic.getName())
                        + "'");
            }
            for (String n = found; n != null; n = parents.get(n)) datasets.add(n);
        }
    }

    /**
     * Fail-closed helper for the no-relationships case of {@link #addRestrictedJoinPaths}: any
     * caller-matched restricted dataset that the shelf does not already name is unenforceable
     * and denies the query.
     */
    private static void denyUnjoinableRestrictedDatasets(
            Set<String> datasets, OssieModelDto semantic, OssieRoleContext roleContext) {
        if (semantic.getDatasets() == null) return;
        for (OssieModelDto.Dataset ds : semantic.getDatasets()) {
            if (ds.getName() == null || datasets.contains(ds.getName())) continue;
            if (!roleContext.rowPredicatesFor(ds.getName()).isEmpty()) {
                throw new SaikuAccessDeniedException("Access denied: row-level security for dataset '"
                        + ds.getName()
                        + "' cannot be enforced because the model declares no relationships and the"
                        + " query does not name the dataset");
            }
        }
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
     * <p>When the model declares an ANSI_SQL expression on the field, we use it — this covers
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

    /** Walk the semantic model for a field's ANSI_SQL expression. Returns null when absent. */
    private String lookupFieldExpression(OssieModelDto semantic, String datasetName, String fieldName) {
        if (semantic == null || datasetName == null || fieldName == null) return null;
        for (OssieModelDto.Dataset ds : semantic.getDatasets()) {
            if (!datasetName.equalsIgnoreCase(ds.getName())) continue;
            for (OssieModelDto.Field field : ds.getFields()) {
                if (fieldName.equalsIgnoreCase(field.getName())) {
                    return field.getExpression();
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
            boolean backslashIsData) {
        String dataset = f.getDataset() == null ? roleContext.resolveUnqualifiedField(f.getField()) : f.getDataset();
        String colExpr = lookupFieldExpression(semantic, dataset, f.getField());
        String colName = (colExpr != null && !colExpr.isBlank()) ? colExpr : f.getField();
        String col = quoteRef(dataset) + "." + quoteRef(colName);
        String op = f.getOp() == null ? "EQ" : f.getOp().toUpperCase();
        switch (op) {
            case "EQ":
                return col + " = " + literal(f.getValue(), backslashIsData);
            case "NEQ":
                return col + " <> " + literal(f.getValue(), backslashIsData);
            case "LT":
                return col + " < " + literal(f.getValue(), backslashIsData);
            case "LTE":
                return col + " <= " + literal(f.getValue(), backslashIsData);
            case "GT":
                return col + " > " + literal(f.getValue(), backslashIsData);
            case "GTE":
                return col + " >= " + literal(f.getValue(), backslashIsData);
            case "IN": {
                if (f.getValues().isEmpty()) {
                    // Empty IN would break the SQL parser — synthesize the trivially-false predicate
                    // so the caller sees zero rows rather than a parse error.
                    return "1 = 0";
                }
                List<String> lits = new ArrayList<>();
                for (String v : f.getValues()) lits.add(literal(v, backslashIsData));
                return col + " IN (" + String.join(", ", lits) + ")";
            }
            case "BETWEEN": {
                if (f.getValues().size() < 2) {
                    throw new IllegalArgumentException("BETWEEN filter requires two values");
                }
                return col + " BETWEEN " + literal(f.getValues().get(0), backslashIsData) + " AND "
                        + literal(f.getValues().get(1), backslashIsData);
            }
            case "IS_NULL":
                return col + " IS NULL";
            case "IS_NOT_NULL":
                return col + " IS NOT NULL";
            default:
                throw new IllegalArgumentException("Unsupported filter op: " + f.getOp());
        }
    }

    /**
     * Encode a literal for the WHERE clause. Numeric-looking values pass through unquoted;
     * strings get single-quoted with any embedded quote doubled per SQL standard. NULL passes
     * through as the SQL keyword — a null on the wire becomes a plain equality with the SQL
     * literal, which is deliberately incorrect (SQL requires {@code IS NULL}); operators that
     * genuinely mean "check for null" should use {@code IS_NULL}/{@code IS_NOT_NULL} ops.
     */
    private String literal(String v, boolean backslashIsData) {
        if (v == null) return "NULL";
        if (v.matches("-?\\d+(\\.\\d+)?")) return v;
        if (!backslashIsData && v.indexOf('\\') >= 0) {
            throw new IllegalArgumentException(
                    "Filter values containing a backslash are not supported on this warehouse"
                            + " (its SQL dialect treats backslash as an escape character; saiku#2319)");
        }
        return "'" + v.replace("'", "''") + "'";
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
