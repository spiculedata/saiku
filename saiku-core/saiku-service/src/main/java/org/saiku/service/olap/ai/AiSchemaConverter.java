/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.olap.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.saiku.olap.dto.SaikuCube;
import org.saiku.olap.query2.ThinQuery;

/**
 * Validates an {@link AiQueryRequest} against a live {@link AiSchema} and
 * produces an MDX-mode {@link ThinQuery} the existing ThinQueryService can
 * execute.
 *
 * <p>The converter is pure: no olap4j, no Mondrian, no I/O. All schema
 * lookups happen in-memory against the cached AiSchema. This is what
 * makes the unit tests trivial — the resource layer builds the schema
 * once via olap4j and hands it in.
 */
public class AiSchemaConverter {

    /**
     * Upper bound for {@link AiQueryRequest#getLimit()}. Anything above this
     * is rejected with a {@code VALIDATION_ERROR} envelope so a bad agent
     * request can't HEAD() a 100M-row set out of Mondrian. 10k matches the
     * SPA's pager default; tune via patch if the deployment needs more.
     */
    public static final int AI_QUERY_LIMIT_MAX = 10_000;

    /**
     * Convert + validate.
     *
     * @throws AiValidationException with field/available populated if any
     *         name in the request fails to resolve.
     */
    public ThinQuery convert(AiQueryRequest req, AiSchema schema) {
        if (req == null) throw new AiValidationException("request", "Request body required", null);
        if (req.getCube() == null) throw new AiValidationException("cube", "cube ref required", null);
        // All four cube-ref fields are required for downstream Mondrian
        // resolution; a partial object ({"cubeName":"Sales"} alone) would
        // crash with a connection NPE during execution. Reject up-front
        // with a structured 400.
        AiCubeRef ref = req.getCube();
        if (isBlank(ref.getConnectionName())
                || isBlank(ref.getCatalog())
                || isBlank(ref.getSchema())
                || isBlank(ref.getCubeName())) {
            throw new AiValidationException(
                    "cube",
                    "cube ref must specify connectionName, catalog, schema, and cubeName "
                            + "(or be a 'connection/catalog/schema/cubeName' string).",
                    null);
        }
        if (req.getMeasures() == null || req.getMeasures().isEmpty()) {
            throw new AiValidationException("measures", "At least one measure required", null);
        }
        // saiku#864: reject negative limit and clamp the upper bound. Limit
        // semantics are "0 or absent = no cap" by design (documented in the
        // schema field description), so 0 is fine — but a negative value
        // silently routed to the no-cap path before this guard, and a
        // 99,999,999-row HEAD() against a large cube is a memory bomb.
        int limit = req.getLimit();
        if (limit < 0) {
            throw new AiValidationException(
                    "limit",
                    "limit must be >= 0. Use 0 (or omit) for no cap, or a positive integer up to " + AI_QUERY_LIMIT_MAX
                            + ". Got " + limit + ".",
                    null);
        }
        if (limit > AI_QUERY_LIMIT_MAX) {
            throw new AiValidationException(
                    "limit",
                    "limit must be <= " + AI_QUERY_LIMIT_MAX
                            + " to prevent unbounded result-set generation. Got " + limit
                            + ". For larger result sets, page client-side or refine the query.",
                    null);
        }
        // Reject duplicate measures up-front. Without this guard the records
        // renderer silently drops the duplicate's cell (same map-key collision
        // as saiku#789's multi-axis crossjoin path) — agents have no signal
        // that anything went wrong (saiku#796).
        java.util.Set<String> seenMeasures = new java.util.LinkedHashSet<>();
        for (AiMeasureSelection m : req.getMeasures()) {
            String mn = m == null ? null : m.getName();
            if (mn == null) continue;
            String key = AiSchema.key(mn);
            if (!seenMeasures.add(key)) {
                throw new AiValidationException(
                        "measures",
                        "Measure '" + mn + "' appears more than once. "
                                + "Each measure should appear at most once in `measures[]`.",
                        null);
            }
        }
        if (req.getRows() == null || req.getRows().isEmpty()) {
            // We allow no rows (degenerate: SELECT measures ON COLUMNS FROM cube),
            // but the agent almost always wants rows. Don't error — just emit.
        }

        // Mondrian rejects MDX where the same hierarchy appears in both an
        // axis and the slicer ("Hierarchy '...' appears in more than one
        // independent axis"). Detect that here so the agent gets a 400 with
        // field-level pointer + teaching message, not a 500 (saiku#784).
        validateNoAxisFilterHierarchyOverlap(req, schema);

        // saiku#1918 (17a): PII-tagged columns are refused on EVERY query axis before any name
        // reaches the MDX. See validatePiiPolicy for the full contract.
        validatePiiPolicy(req, schema);

        // saiku#818: levels with declared requiredFilters get pre-flight checked.
        // If the agent touches such a level (rows / columns / filters) and the
        // request's filters[] don't satisfy each requirement, refuse to emit
        // the query rather than waiting for a warehouse-timeout 500.
        validateRequiredFilters(req, schema);

        // Resolve everything to canonical unique names + build MDX.
        StringBuilder mdx = new StringBuilder();

        // saiku#775: named sets prepended as a WITH clause. MDX syntax is
        //   WITH SET [name1] AS (expr1)
        //        SET [name2] AS (expr2)
        //   SELECT ...
        // Multiple SET clauses share a single WITH keyword. Duplicate
        // names are caught here so the agent gets a clean 400 instead of
        // Mondrian's opaque "name already defined" error.
        // saiku#2541: named-set expressions are validated (structure,
        // references, PII) before they are concatenated into the WITH clause.
        validateNamedSets(req, schema);
        if (req.getNamedSets() != null && !req.getNamedSets().isEmpty()) {
            mdx.append("WITH");
            for (AiNamedSet ns : req.getNamedSets()) {
                mdx.append("\nSET ")
                        .append(bracketName(ns.getName()))
                        .append(" AS (")
                        .append(ns.getExpression())
                        .append(")");
            }
            mdx.append("\n");
        }

        // COLUMNS axis: { measures }  CROSSJOIN  columns-axes
        mdx.append("SELECT ");
        if (req.isNonEmpty()) mdx.append("NON EMPTY ");
        mdx.append(buildColumnsAxis(req, schema));
        mdx.append(" ON COLUMNS");

        if (req.getRows() != null && !req.getRows().isEmpty()) {
            mdx.append(",\n");
            if (req.isNonEmpty()) mdx.append("NON EMPTY ");
            mdx.append(buildRowsAxis(req, schema));
            mdx.append(" ON ROWS");
        }

        // Mondrian's MDX parser wants FROM [cubeName], not the
        // connection-prefixed unique name that SaikuCube.getUniqueName()
        // returns. The cube ref's own cube name is what we want.
        mdx.append("\nFROM [").append(schema.getCubeName()).append("]");

        if (req.getFilters() != null && !req.getFilters().isEmpty()) {
            mdx.append("\nWHERE ").append(buildSlicer(req.getFilters(), schema));
        }

        // Build the ThinQuery wrapper.
        ThinQuery tq = new ThinQuery();
        tq.setName(UUID.randomUUID().toString());
        tq.setType(ThinQuery.Type.MDX);
        tq.setMdx(mdx.toString());
        tq.setCube(toSaikuCube(req.getCube(), schema));
        return tq;
    }

    /* ------------------------------------------------------------------ */

    private String buildColumnsAxis(AiQueryRequest req, AiSchema schema) {
        // Measures set lives on the [Measures] hierarchy.
        StringBuilder measuresSet = new StringBuilder("{");
        boolean first = true;
        for (AiMeasureSelection m : req.getMeasures()) {
            AiSchema.Measure resolved = lookupMeasure(m.getName(), schema);
            if (!first) measuresSet.append(", ");
            measuresSet.append(resolved.uniqueName);
            first = false;
        }
        measuresSet.append("}");

        if (req.getColumns() == null || req.getColumns().isEmpty()) {
            return measuresSet.toString();
        }

        rejectDuplicateAxisEntries(req.getColumns(), "columns");
        // Resolve each column axis and group consecutive entries by hierarchy
        // — same MDX shape rule as rows: same-hierarchy crossjoin is illegal,
        // so collapse into Hierarchize({set1, set2}). Across distinct
        // hierarchies (and against measures), keep CROSSJOIN.
        List<ResolvedAxis> resolved = new ArrayList<>();
        for (int i = 0; i < req.getColumns().size(); i++) {
            resolved.add(resolveAxis(req.getColumns().get(i), schema, "columns[" + i + "]"));
        }
        List<String> groupExprs = groupSetExpressionsByHierarchy(resolved);

        // Cross-join: measures × each distinct-hierarchy column group.
        StringBuilder s = new StringBuilder(measuresSet);
        for (String groupExpr : groupExprs) {
            s.insert(0, "CROSSJOIN(");
            s.append(", ").append(groupExpr).append(")");
        }
        return s.toString();
    }

    /** Group consecutive same-hierarchy axes into {@code Hierarchize({...})}
     *  set expressions. Distinct hierarchies stay as standalone set
     *  expressions and are CROSSJOIN-ed by the caller. */
    private static List<String> groupSetExpressionsByHierarchy(List<ResolvedAxis> resolved) {
        List<List<ResolvedAxis>> groups = new ArrayList<>();
        for (ResolvedAxis ra : resolved) {
            if (!groups.isEmpty()) {
                List<ResolvedAxis> last = groups.get(groups.size() - 1);
                if (last.get(0).hierarchy.uniqueName.equals(ra.hierarchy.uniqueName)) {
                    last.add(ra);
                    continue;
                }
            }
            List<ResolvedAxis> g = new ArrayList<>();
            g.add(ra);
            groups.add(g);
        }
        List<String> out = new ArrayList<>();
        for (List<ResolvedAxis> group : groups) {
            if (group.size() == 1) {
                out.add(group.get(0).setExpr);
            } else {
                StringBuilder hier = new StringBuilder("Hierarchize({");
                for (int i = 0; i < group.size(); i++) {
                    if (i > 0) hier.append(", ");
                    hier.append(group.get(i).setExpr);
                }
                hier.append("})");
                out.add(hier.toString());
            }
        }
        return out;
    }

    private String buildRowsAxis(AiQueryRequest req, AiSchema schema) {
        // Resolve each axis to (hierarchy, set-expression) so we can group
        // entries that share a hierarchy. MDX rejects CROSSJOIN of two sets
        // from the same hierarchy ("Tuple contains more than one member of
        // hierarchy"). When the agent asks for, e.g. Store State + Store
        // Name (both under [Store].[Stores]), we emit
        // Hierarchize({stateMembers, nameMembers}) instead — the canonical
        // way to mix levels of one hierarchy. Distinct hierarchies still
        // CROSSJOIN as before.
        rejectDuplicateAxisEntries(req.getRows(), "rows");
        List<ResolvedAxis> resolved = new ArrayList<>();
        for (int i = 0; i < req.getRows().size(); i++) {
            AiAxisSelection r = req.getRows().get(i);
            resolved.add(resolveAxis(r, schema, "rows[" + i + "]"));
        }

        List<String> groupExprs = groupSetExpressionsByHierarchy(resolved);

        // Mondrian's CROSSJOIN is binary — N-ary CROSSJOIN(a,b,c,d) raises
        // "No function matches signature 'CROSSJOIN(<Set>, <Set>, <Set>,
        // <Set>)'". For 3+ distinct-hierarchy groups, nest left-associatively:
        // CROSSJOIN(CROSSJOIN(CROSSJOIN(a, b), c), d). Mirrors the existing
        // columns-axis pattern that inserts "CROSSJOIN(" at the head and
        // appends ", set)" per additional group.
        String rowExpr;
        if (groupExprs.size() == 1) {
            rowExpr = groupExprs.get(0);
        } else {
            StringBuilder s = new StringBuilder(groupExprs.get(0));
            for (int i = 1; i < groupExprs.size(); i++) {
                s.insert(0, "CROSSJOIN(");
                s.append(", ").append(groupExprs.get(i)).append(")");
            }
            rowExpr = s.toString();
        }

        // Apply ordering / top-N. Precedence:
        //   order + limit -> TopCount/BottomCount
        //   order alone   -> Order
        //   limit alone   -> HEAD
        //   neither       -> raw set
        if (req.getOrder() != null && !req.getOrder().isEmpty()) {
            if (req.getOrder().size() > 1) {
                // MDX TopCount/Order take exactly one sort key. We won't
                // silently ignore the extras — they're almost always an
                // agent's misunderstanding of the API (e.g. "SQL-style
                // multi-column ORDER BY"). Reject with a teaching error
                // pointing at the right shape.
                throw new AiValidationException(
                        "order",
                        "Only one sort key is supported. MDX TopCount/Order take a single measure. "
                                + "If you need multi-key sorting, send the primary key in `order[0]` and "
                                + "apply secondary tie-breaks client-side after the response.",
                        null);
            }
            AiOrderBy ob = req.getOrder().get(0);
            // direction must be exactly "asc" or "desc" (case-insensitive).
            // Without this guard, anything that doesn't start with "asc"
            // falls through to descending — silent garbage acceptance.
            String dir = ob.getDirection();
            if (dir != null && !dir.equalsIgnoreCase("asc") && !dir.equalsIgnoreCase("desc")) {
                throw new AiValidationException(
                        "order[0].direction",
                        "direction must be 'asc' or 'desc' (case-insensitive). Got '" + dir + "'.",
                        null);
            }
            AiSchema.Measure m = lookupMeasure(ob.getBy(), schema);
            if (req.getLimit() > 0) {
                if (ob.isAscending()) {
                    // saiku#1801: BottomCount ranks BEFORE the axis's NON EMPTY.
                    // Members with no value for the measure are the lowest of
                    // all, so they fill the budget and are then stripped: a
                    // request for 8 rows came back with 3, status SUCCESS, no
                    // hint why. Rank a pre-filtered set so the N that survive
                    // are the N that were asked for. TopCount needs none of
                    // this -- nulls sort last there, and never make the cut.
                    //
                    // Only when the caller wants non-empty rows. "Bottom 5 by
                    // Sales with the empties" is a coherent question (which
                    // members have no data?) and the filter would silently
                    // answer a different one.
                    String rankSet =
                            req.isNonEmpty() ? "FILTER(" + rowExpr + ", NOT ISEMPTY(" + m.uniqueName + "))" : rowExpr;
                    rowExpr = "BottomCount(" + rankSet + ", " + req.getLimit() + ", " + m.uniqueName + ")";
                } else {
                    rowExpr = "TopCount(" + rowExpr + ", " + req.getLimit() + ", " + m.uniqueName + ")";
                }
            } else {
                rowExpr = "Order(" + rowExpr + ", " + m.uniqueName + ", " + (ob.isAscending() ? "BASC" : "BDESC") + ")";
            }
        } else if (req.getLimit() > 0) {
            rowExpr = "HEAD(" + rowExpr + ", " + req.getLimit() + ")";
        }

        if (req.isVisualTotals()) {
            return "VISUALTOTALS(" + rowExpr + ")";
        }
        return rowExpr;
    }

    private String axisSet(AiAxisSelection sel, AiSchema schema, String fieldPath) {
        return resolveAxis(sel, schema, fieldPath).setExpr;
    }

    /** Pairs an axis's resolved hierarchy with its emitted set expression. */
    private static final class ResolvedAxis {
        final AiSchema.Hierarchy hierarchy;
        final AiSchema.Level level;
        final String setExpr;

        ResolvedAxis(AiSchema.Hierarchy hierarchy, AiSchema.Level level, String setExpr) {
            this.hierarchy = hierarchy;
            this.level = level;
            this.setExpr = setExpr;
        }
    }

    private ResolvedAxis resolveAxis(AiAxisSelection sel, AiSchema schema, String fieldPath) {
        AiSchema.Hierarchy hierarchy = lookupHierarchy(sel, schema, fieldPath);
        AiSchema.Level level = lookupLevelOnHierarchy(hierarchy, sel.getLevel(), fieldPath);

        String setExpr;
        if (sel.getMembers() != null && !sel.getMembers().isEmpty()) {
            // saiku#1774: members may sit at an ANCESTOR level of the axis level —
            // "show me the Warehouse Names under [Warehouses].[USA].[WA]". That is
            // the shape a dashboard/App context filter produces when it scopes a
            // coarse level while a tile groups by a finer one. Previously the only
            // options were to reject it or to collapse the axis down to the filter's
            // level, which silently turned a 13-warehouse ranked list into a single
            // "WA" row. Emit Descendants() instead: it keeps the tile's own grain
            // and stays axis-only, so it never trips Mondrian's
            // hierarchy-on-axis-and-slicer rule the way a WHERE clause would.
            boolean ancestorScope = allMembersAtAncestorLevel(sel.getMembers(), level, hierarchy);
            StringBuilder s = new StringBuilder("{");
            for (int i = 0; i < sel.getMembers().size(); i++) {
                String m = sel.getMembers().get(i);
                validateMemberRef(m, fieldPath + ".members[" + i + "]");
                if (!ancestorScope) {
                    validateMemberLevelMatch(m, level, hierarchy, fieldPath + ".members[" + i + "]");
                } else {
                    // Still enforce dim/hierarchy agreement — only the depth check
                    // is relaxed, and only because we're about to descend from it.
                    validateMemberDimHierMatch(m, hierarchy, fieldPath + ".members[" + i + "]");
                }
                if (i > 0) s.append(", ");
                s.append(m);
            }
            s.append("}");
            setExpr = ancestorScope ? "Descendants(" + s + ", " + level.uniqueName + ")" : s.toString();
        } else {
            setExpr = level.uniqueName + ".Members";
        }
        return new ResolvedAxis(hierarchy, level, setExpr);
    }

    private String buildSlicer(List<AiFilterSelection> filters, AiSchema schema) {
        // Each filter becomes a slicer tuple-element. Multiple filters
        // cross-join into a tuple: (slicer1, slicer2, ...).
        //
        // Mondrian's WHERE clause expects a tuple of *single* members
        // (or expressions that resolve to one). A bare set like
        // {m1, m2} or Descendants(...) raises "Descendants() expects a
        // tuple, got a set". So whenever a filter produces a set we wrap
        // it in Aggregate(...) — which collapses the set to a single
        // implicit-aggregation point on that dimension.
        //
        // Two filters on the same hierarchy would also produce a tuple
        // with two members of one hierarchy, which Mondrian rejects.
        // Reject up-front with a teaching error so the agent merges them
        // into one filter with op:"in" + combined members instead.
        //
        // This method is a thin orchestrator (saiku#1161): the
        // cross-filter collision pass, per-filter member validation, the
        // per-op element builder, and the tuple-of-sets CROSSJOIN rewrite
        // are each factored into a dedicated helper. The order of those
        // calls is load-bearing — see each helper's javadoc.
        validateNoDuplicateFilterHierarchy(filters, schema);

        StringBuilder s = new StringBuilder("(");
        for (int i = 0; i < filters.size(); i++) {
            AiFilterSelection f = filters.get(i);
            String fieldPath = "filters[" + i + "]";
            AiAxisSelection probe = new AiAxisSelection(f.getDimension(), f.getHierarchy(), f.getLevel());
            AiSchema.Level level = lookupLevel(probe, schema, fieldPath);

            String op = f.getOp() == null ? "in" : f.getOp().toLowerCase();
            List<String> members = f.getMembers() == null ? java.util.Collections.emptyList() : f.getMembers();
            // Reject anything in `members[]` that isn't a strict member-reference
            // form before it gets spliced into the MDX (saiku#786). Also runs
            // the per-filter dedupe-by-leaf and dim/hier prefix checks. Skipped
            // for op=relative, which doesn't read members[].
            validateFilterMembers(probe, op, members, schema, fieldPath);

            if (i > 0) s.append(", ");

            // Mondrian's slicer accepts a bare set and applies implicit
            // aggregation across its members. Wrapping with Aggregate()
            // turns the slicer-element into a Numeric Expression and
            // confuses the parser ("No function matches signature
            // '{<Numeric Expression>}'") when the set is in the WHERE
            // position. Emit the set form directly.
            s.append(buildSlicerElement(f, op, members, level, fieldPath).expr);
        }
        s.append(")");
        return rewriteTupleOfSets(s.toString(), filters);
    }

    /**
     * First pass over ALL filters: reject two filters that target the same
     * hierarchy. This MUST run to completion before any tuple element is
     * built — a collision in a later filter throws before an earlier
     * filter's member-validation error would (saiku#784). Keep it a
     * distinct pass; do not fuse into the build loop.
     */
    private void validateNoDuplicateFilterHierarchy(List<AiFilterSelection> filters, AiSchema schema) {
        java.util.Set<String> seenHierarchies = new java.util.LinkedHashSet<>();
        for (int i = 0; i < filters.size(); i++) {
            AiFilterSelection f = filters.get(i);
            String fieldPath = "filters[" + i + "]";
            AiAxisSelection probe = new AiAxisSelection(f.getDimension(), f.getHierarchy(), f.getLevel());
            AiSchema.Hierarchy h = lookupHierarchy(probe, schema, fieldPath);
            if (!seenHierarchies.add(h.uniqueName)) {
                throw new AiValidationException(
                        fieldPath + ".hierarchy",
                        "Multiple filters target hierarchy '" + h.name
                                + "'. Mondrian's WHERE clause is a tuple — combine them into one filter "
                                + "with op:'in' and all the members in `members[]` (or op:'between' for a range).",
                        null);
            }
        }
    }

    /**
     * Per-filter member validation — the AI-query injection defense
     * (saiku#786, #798, #799, #804). Runs the strict member-ref syntax
     * check, the &lt;2-segment "dimension itself" guard, the per-filter
     * dedupe-by-leaf (skipped for op=between), and the dim/hier prefix
     * match — in that exact order. No-op for op=relative, which doesn't
     * read members[]. The {@code seenLeaf} map is local so it resets per
     * filter.
     */
    private void validateFilterMembers(
            AiAxisSelection probe, String op, List<String> members, AiSchema schema, String fieldPath) {
        if ("relative".equals(op)) return;
        AiSchema.Hierarchy filterHier = lookupHierarchy(probe, schema, fieldPath);
        // Detect duplicate-by-leaf-segment within this filter's
        // members[] — catches the same-logical-member-two-ref-forms
        // pattern that silently double-counts in Mondrian's bare-set
        // slicer (saiku#804). Within a single filter all members are
        // at the same declared level, so two refs sharing the same
        // leaf-segment caption resolve to the same member.
        java.util.Map<String, Integer> seenLeaf = new java.util.LinkedHashMap<>();
        for (int mi = 0; mi < members.size(); mi++) {
            String mref = members.get(mi);
            validateMemberRef(mref, fieldPath + ".members[" + mi + "]");
            // Slicer members must be at least [Dim].[Member] —
            // a single-segment ref is the dim itself, not a member.
            // Mirrors the iter 141 axis-side check; without this,
            // the slicer splices `WHERE ([Dim])` and Mondrian 500s.
            if (countBracketedSegments(mref) < 2) {
                throw new AiValidationException(
                        fieldPath + ".members[" + mi + "]",
                        "Member '" + mref + "' is the dimension itself, not a member. "
                                + "Member refs need at least [Dim].[Member] or [Dim].[Hier].[Member].",
                        null);
            }
            // Skip dedupe for op=between — its members are [start, end]
            // positional pair, and a degenerate range [X]:[X] (same
            // start and end) is the legitimate way to express "a
            // single member range" (covered by iter 216).
            if (!"between".equals(op)) {
                String leaf = lastBracketSegmentLower(mref);
                Integer prev = seenLeaf.put(leaf, mi);
                if (prev != null) {
                    throw new AiValidationException(
                            fieldPath + ".members[" + mi + "]",
                            "Member '" + mref + "' resolves to the same member as "
                                    + fieldPath + ".members[" + prev
                                    + "] ('" + members.get(prev) + "'). "
                                    + "Mondrian aggregates duplicates without deduplication "
                                    + "and would silently double-count. "
                                    + "Use only one ref form per logical member.",
                            null);
                }
            }
            // Also assert the member's dim+hier prefix matches the
            // declared filter dim+hier (saiku#798, saiku#799). The
            // level depth check is skipped because slicer members can
            // sit at any depth (op=in with a Year member while
            // level=Quarter is a valid pattern). Dim+hier checks are
            // the ones safe to apply uniformly to slicers.
            String[] dimHier = firstTwoSegments(mref);
            if (filterHier != null && dimHier != null && dimHier[0] != null) {
                String expectedDim = extractDimFromHierarchyUniqueName(filterHier.uniqueName);
                if (expectedDim != null && !expectedDim.equalsIgnoreCase(dimHier[0])) {
                    throw new AiValidationException(
                            fieldPath + ".members[" + mi + "]",
                            "Member '" + mref + "' belongs to dimension '" + dimHier[0]
                                    + "', but the filter declares dimension '" + expectedDim
                                    + "'. Move the member into a filter on its own dimension, "
                                    + "or supply a member from '" + expectedDim + "'.",
                            null);
                }
                String expectedHier = extractHierFromHierarchyUniqueName(filterHier.uniqueName, expectedDim);
                if (expectedHier != null && dimHier[1] != null && !expectedHier.equalsIgnoreCase(dimHier[1])) {
                    throw new AiValidationException(
                            fieldPath + ".members[" + mi + "]",
                            "Member '" + mref + "' belongs to hierarchy '" + dimHier[1]
                                    + "' under dimension '" + dimHier[0]
                                    + "', but the filter declares hierarchy '" + expectedHier
                                    + "'. Supply a member from hierarchy '" + expectedHier + "'.",
                            null);
                }
            }
        }
    }

    /** A slicer tuple-element and whether it is a set expression. The
     *  {@code isSet} flag mirrors {@link #slicerHasSet} per op; the two are
     *  deliberately kept independent so they stay in lock-step (saiku#1161). */
    private static final class SlicerElement {
        final String expr;
        final boolean isSet;

        SlicerElement(String expr, boolean isSet) {
            this.expr = expr;
            this.isSet = isSet;
        }
    }

    /**
     * Build one slicer tuple-element from a filter — the per-op switch.
     * Emits MDX byte-identical to the inline version: 'in' single member
     * is a bare member, 'in' &gt;=2 is '{m1, m2, ...}', 'not_in' is
     * 'Except(level.Members, {...})', 'between' is '{mA : mB}',
     * 'descendants_of' is a bare member, 'relative' delegates to
     * {@link #relativeSet}. Every AiValidationException is preserved.
     */
    private SlicerElement buildSlicerElement(
            AiFilterSelection f, String op, List<String> members, AiSchema.Level level, String fieldPath) {
        String expr;
        boolean isSet;
        switch (op) {
            case "in": {
                if (members.isEmpty()) {
                    throw new AiValidationException(
                            fieldPath + ".members", "'in' filter must specify at least one member", null);
                }
                if (members.size() == 1) {
                    expr = members.get(0);
                    isSet = false;
                } else {
                    StringBuilder set = new StringBuilder("{");
                    for (int j = 0; j < members.size(); j++) {
                        if (j > 0) set.append(", ");
                        set.append(members.get(j));
                    }
                    set.append("}");
                    expr = set.toString();
                    isSet = true;
                }
                break;
            }
            case "not_in": {
                if (members.isEmpty()) {
                    throw new AiValidationException(
                            fieldPath + ".members", "'not_in' filter must specify at least one member", null);
                }
                StringBuilder set = new StringBuilder();
                set.append("Except(").append(level.uniqueName).append(".Members, {");
                for (int j = 0; j < members.size(); j++) {
                    if (j > 0) set.append(", ");
                    set.append(members.get(j));
                }
                set.append("})");
                expr = set.toString();
                isSet = true;
                break;
            }
            case "between": {
                if (members.size() != 2) {
                    throw new AiValidationException(
                            fieldPath + ".members", "'between' filter requires exactly 2 members [start, end]", null);
                }
                // Mondrian's `:` range operator requires both endpoints
                // at the same level. Heterogeneous depths (Year :
                // Quarter) make Mondrian crash with "Internal error"
                // (saiku#802). Skip key-form refs (same caveat as
                // saiku#790's level-depth check).
                String mA = members.get(0);
                String mB = members.get(1);
                if (mA != null && mB != null && mA.indexOf("&[") < 0 && mB.indexOf("&[") < 0) {
                    int depthA = countBracketedSegments(mA);
                    int depthB = countBracketedSegments(mB);
                    if (depthA != depthB) {
                        throw new AiValidationException(
                                fieldPath + ".members",
                                "'between' endpoints must be at the same level. "
                                        + "Member 0 has " + depthA + " bracketed segments, member 1 has "
                                        + depthB + ".",
                                null);
                    }
                }
                // Standard MDX range: m1 : m2 returns the set of
                // members from m1 to m2 inclusive at their common
                // level. Mondrian's slicer accepts the bare range.
                expr = "{" + mA + " : " + mB + "}";
                isSet = true;
                break;
            }
            case "descendants_of": {
                if (members.size() != 1) {
                    throw new AiValidationException(
                            fieldPath + ".members", "'descendants_of' filter requires exactly 1 member", null);
                }
                // In WHERE position, a non-leaf member is already the
                // aggregate of all its descendants — that's how
                // Mondrian's natural roll-up works. Emitting the
                // member alone (instead of Descendants(member)) gives
                // the same numeric answer with MDX that parses
                // reliably across Mondrian's function-overload rules.
                expr = members.get(0);
                isSet = false;
                break;
            }
            case "relative": {
                // Reject `members[]` being populated alongside a
                // relative preset — it's silently dropped otherwise,
                // and an agent that supplied both is almost certainly
                // confused about which one will take effect.
                if (!members.isEmpty()) {
                    throw new AiValidationException(
                            fieldPath + ".members",
                            "'relative' filter doesn't read `members[]`. "
                                    + "Either drop the relative preset and use op=in with the members, "
                                    + "or drop the members and rely on the preset (value + n).",
                            null);
                }
                expr = relativeSet(f, level, fieldPath);
                isSet = isRelativeSet(f);
                break;
            }
            default:
                throw new AiValidationException(
                        fieldPath + ".op",
                        "Unknown filter op '" + f.getOp() + "'",
                        java.util.Arrays.asList("in", "not_in", "between", "descendants_of", "relative"));
        }
        return new SlicerElement(expr, isSet);
    }

    /**
     * Post-pass for the assembled tuple slicer. If there are &ge;2 filters
     * AND any of them is a set, the bare tuple-of-sets form
     * '({set1}, {set2})' is illegal — Mondrian returns "No function matches
     * signature '(&lt;Set&gt;, &lt;Set&gt;)'" (saiku#801). Rewrite to a
     * single-element slicer over the CROSSJOIN of the constituent sets,
     * which Mondrian implicitly aggregates the same way a single set is
     * implicitly aggregated. Single-filter sets keep the bare form to avoid
     * the iter-1 digit-only-leaves parser quirk.
     */
    private static String rewriteTupleOfSets(String slicer, List<AiFilterSelection> filters) {
        if (filters.size() >= 2 && slicerHasSet(filters)) {
            StringBuilder cj = new StringBuilder();
            cj.append("CROSSJOIN(");
            // The slicer we just built is '(e1, e2, ..., eN)'.
            // Strip the outer parens and reassemble as
            // CROSSJOIN(CROSSJOIN(e1, e2), e3, ...) — Mondrian's
            // CROSSJOIN is binary, so left-nest for N≥3 (mirroring the
            // rows-axis pattern). For N=2 the simple form works.
            String inner = slicer.substring(1, slicer.length() - 1);
            String[] parts = splitTopLevelCommas(inner);
            if (parts.length == 1) {
                return slicer;
            }
            StringBuilder ch = new StringBuilder(parts[0]);
            for (int k = 1; k < parts.length; k++) {
                ch.insert(0, "CROSSJOIN(");
                ch.append(", ").append(parts[k]).append(")");
            }
            return "(" + ch.toString() + ")";
        }
        return slicer;
    }

    /** Returns true when any filter in the list will emit a set
     *  expression. Mirrors the isSet decisions inside the switch. */
    private static boolean slicerHasSet(List<AiFilterSelection> filters) {
        for (AiFilterSelection f : filters) {
            String op = f.getOp() == null ? "in" : f.getOp().toLowerCase();
            List<String> members = f.getMembers() == null ? java.util.Collections.emptyList() : f.getMembers();
            switch (op) {
                case "in":
                    if (members.size() > 1) return true;
                    break;
                case "not_in":
                case "between":
                    return true;
                case "relative":
                    if (isRelativeSet(f)) return true;
                    break;
                default:
                    break;
            }
        }
        return false;
    }

    /** Split a string like 'a, b, c' on top-level commas — commas inside
     *  brackets or parentheses are preserved. Needed because slicer
     *  elements can themselves contain commas (Aggregate({a, b})). */
    private static String[] splitTopLevelCommas(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '{' || c == '[') depth++;
            else if (c == ')' || c == '}' || c == ']') depth--;
            else if (c == ',' && depth == 0) {
                out.add(s.substring(start, i).trim());
                start = i + 1;
            }
        }
        out.add(s.substring(start).trim());
        return out.toArray(new String[0]);
    }

    /**
     * Of the relative presets, {@code previous_period} is the only one
     * that resolves to a single member ({@code Tail(...).Item(0)}). The
     * rest are sets and must be Aggregate-wrapped in the slicer.
     */
    private static boolean isRelativeSet(AiFilterSelection f) {
        return !"previous_period".equalsIgnoreCase(f.getValue());
    }

    /**
     * Translate a {@code "relative"} filter into an MDX set expression
     * over the given level. Presets:
     *
     * <ul>
     *   <li>{@code last_n_days|last_n_months|last_n_quarters|last_n_years} —
     *       {@code Tail(level.Members, n)}. Picks the most-recent N members
     *       on the level. The agent picks the level matching the period
     *       ({@code Day}/{@code Month}/{@code Quarter}/{@code Year}).</li>
     *   <li>{@code ytd|mtd|qtd} — {@code Ytd()|Mtd()|Qtd()}. Relies on the
     *       cube's time-dimension default member; if the cube author
     *       didn't anchor it, the agent should switch to {@code last_n_*}.</li>
     *   <li>{@code previous_period} — {@code Tail(level.Members, 2).Item(0)}.
     *       The member immediately preceding the latest member that has
     *       data in the cube — NOT "yesterday" relative to wall-clock time.
     *       If the warehouse is stale, this is stale too.</li>
     * </ul>
     *
     * <p>{@code same_period_last_year} is intentionally NOT supported in v1.
     * At Year level it would be identical to {@code previous_period}; at
     * Month/Quarter level the year-aware equivalent requires a hierarchy-
     * aware ParallelPeriod we don't yet introspect, and shipping it as a
     * silent fall-through to "second-most-recent" would be a footgun.
     */
    private String relativeSet(AiFilterSelection f, AiSchema.Level level, String fieldPath) {
        String preset = f.getValue() == null ? "" : f.getValue().toLowerCase();
        if (preset.isEmpty()) {
            throw new AiValidationException(
                    fieldPath + ".value",
                    "'relative' filter requires value=last_n_days|last_n_months|last_n_quarters|last_n_years|ytd|mtd|qtd|previous_period",
                    null);
        }
        switch (preset) {
            case "last_n_days":
            case "last_n_months":
            case "last_n_quarters":
            case "last_n_years": {
                int n = f.getN();
                if (n <= 0) {
                    // Silently coercing n<=0 to 1 was masking agent typos.
                    // The presets require a positive count.
                    throw new AiValidationException(
                            fieldPath + ".n", "'" + preset + "' requires n >= 1. Got " + n + ".", null);
                }
                return "Tail(" + level.uniqueName + ".Members, " + n + ")";
            }
            case "ytd":
                return "Ytd()";
            case "mtd":
                return "Mtd()";
            case "qtd":
                return "Qtd()";
            case "previous_period":
                return "Tail(" + level.uniqueName + ".Members, 2).Item(0)";
            default:
                throw new AiValidationException(
                        fieldPath + ".value",
                        "Unknown relative preset '" + f.getValue() + "'",
                        java.util.Arrays.asList(
                                "last_n_days",
                                "last_n_months",
                                "last_n_quarters",
                                "last_n_years",
                                "ytd",
                                "mtd",
                                "qtd",
                                "previous_period"));
        }
    }

    /* ------------------ name resolution ------------------------------- */

    private AiSchema.Measure lookupMeasure(String name, AiSchema schema) {
        if (name == null || name.isEmpty()) {
            throw new AiValidationException("measures[].name", "Measure name required", availableMeasureNames(schema));
        }
        String k = AiSchema.key(name);
        AiSchema.Measure m = schema.measures.get(k);
        if (m == null) {
            // Phase 3: display-name alias fallback.
            String aliasTarget = schema.measureAliases.get(k);
            if (aliasTarget != null) m = schema.measures.get(aliasTarget);
        }
        if (m == null) {
            throw new AiValidationException(
                    "measures[].name", "Unknown measure '" + name + "'", availableMeasureNames(schema));
        }
        return m;
    }

    /** Canonical names plus any display-name aliases — so error messages
     *  list every string the agent could have used. */
    private static List<String> availableMeasureNames(AiSchema schema) {
        List<String> out = new ArrayList<>();
        for (AiSchema.Measure m : schema.measures.values()) {
            out.add(m.name);
            if (m.displayName != null && !m.displayName.isEmpty()) out.add(m.displayName);
        }
        return out;
    }

    private AiSchema.Level lookupLevel(AiAxisSelection sel, AiSchema schema, String fieldPath) {
        AiSchema.Hierarchy hier = lookupHierarchy(sel, schema, fieldPath);
        return lookupLevelOnHierarchy(hier, sel.getLevel(), fieldPath);
    }

    private AiSchema.Hierarchy lookupHierarchy(AiAxisSelection sel, AiSchema schema, String fieldPath) {
        if (sel.getDimension() == null || sel.getDimension().isEmpty()) {
            throw new AiValidationException(
                    fieldPath + ".dimension", "Dimension required", availableDimensionNames(schema));
        }
        String dimK = AiSchema.key(sel.getDimension());
        AiSchema.Dimension dim = schema.dimensions.get(dimK);
        if (dim == null) {
            String aliasTarget = schema.dimensionAliases.get(dimK);
            if (aliasTarget != null) dim = schema.dimensions.get(aliasTarget);
        }
        if (dim == null) {
            throw new AiValidationException(
                    fieldPath + ".dimension",
                    "Unknown dimension '" + sel.getDimension() + "'",
                    availableDimensionNames(schema));
        }
        if (sel.getHierarchy() == null || sel.getHierarchy().isEmpty()) {
            // Pick the single hierarchy if there's only one; otherwise demand explicit.
            if (dim.hierarchies.size() == 1) {
                return dim.hierarchies.values().iterator().next();
            }
            throw new AiValidationException(
                    fieldPath + ".hierarchy",
                    "Dimension '" + dim.name + "' has multiple hierarchies; specify one",
                    availableHierarchyNames(dim));
        }
        String hierK = AiSchema.key(sel.getHierarchy());
        AiSchema.Hierarchy hier = dim.hierarchies.get(hierK);
        if (hier == null) {
            String aliasTarget = dim.hierarchyAliases.get(hierK);
            if (aliasTarget != null) hier = dim.hierarchies.get(aliasTarget);
        }
        if (hier == null) {
            throw new AiValidationException(
                    fieldPath + ".hierarchy",
                    "Unknown hierarchy '" + sel.getHierarchy() + "' on dimension '" + dim.name + "'",
                    availableHierarchyNames(dim));
        }
        return hier;
    }

    private AiSchema.Level lookupLevelOnHierarchy(AiSchema.Hierarchy hier, String levelName, String fieldPath) {
        if (levelName == null || levelName.isEmpty()) {
            throw new AiValidationException(fieldPath + ".level", "Level required", availableLevelNames(hier));
        }
        String lvlK = AiSchema.key(levelName);
        AiSchema.Level level = hier.levels.get(lvlK);
        if (level == null) {
            String aliasTarget = hier.levelAliases.get(lvlK);
            if (aliasTarget != null) level = hier.levels.get(aliasTarget);
        }
        if (level == null) {
            throw new AiValidationException(
                    fieldPath + ".level",
                    "Unknown level '" + levelName + "' on hierarchy '" + hier.name + "'",
                    availableLevelNames(hier));
        }
        return level;
    }

    private static List<String> availableDimensionNames(AiSchema schema) {
        List<String> out = new ArrayList<>();
        for (AiSchema.Dimension d : schema.dimensions.values()) {
            out.add(d.name);
            if (d.displayName != null && !d.displayName.isEmpty()) out.add(d.displayName);
        }
        return out;
    }

    private static List<String> availableHierarchyNames(AiSchema.Dimension d) {
        List<String> out = new ArrayList<>();
        for (AiSchema.Hierarchy h : d.hierarchies.values()) {
            out.add(h.name);
            if (h.displayName != null && !h.displayName.isEmpty()) out.add(h.displayName);
        }
        return out;
    }

    private static List<String> availableLevelNames(AiSchema.Hierarchy h) {
        List<String> out = new ArrayList<>();
        for (AiSchema.Level l : h.levels.values()) {
            out.add(l.name);
            if (l.displayName != null && !l.displayName.isEmpty()) out.add(l.displayName);
        }
        return out;
    }

    private static List<String> canonicalNames(java.util.Collection<?> items) {
        List<String> out = new ArrayList<>();
        for (Object o : items) {
            if (o instanceof AiSchema.Measure) out.add(((AiSchema.Measure) o).name);
            else if (o instanceof AiSchema.Dimension) out.add(((AiSchema.Dimension) o).name);
            else if (o instanceof AiSchema.Hierarchy) out.add(((AiSchema.Hierarchy) o).name);
            else if (o instanceof AiSchema.Level) out.add(((AiSchema.Level) o).name);
        }
        return out;
    }

    private static SaikuCube toSaikuCube(AiCubeRef ref, AiSchema schema) {
        // saiku#811: prefer the canonical (matched) cube ref attached to the
        // schema by OlapAiCubeMetadataService. The agent-supplied `ref` may
        // carry mixed-case identifiers that the validator resolved
        // case-insensitively but Mondrian's native-cube loader compares
        // case-sensitively — building a SaikuCube from the canonical ref
        // closes that asymmetry. Falls back to agent-supplied ref when
        // canonicalCube isn't set (test fixtures using the 3-arg AiSchema
        // constructor that don't go through the metadata service).
        AiCubeRef src = schema.canonicalCube != null ? schema.canonicalCube : ref;
        return new SaikuCube(
                src.getConnectionName(),
                schema.getCubeUniqueName(),
                src.getCubeName(),
                schema.getCubeName(),
                src.getCatalog(),
                src.getSchema());
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * Reject member refs whose depth doesn't match the declared level's
     * position in the hierarchy. Without this, agents that supply a member
     * at the wrong level (e.g. {@code level: "Product Family"} but
     * {@code members: ["[Product].[Products].[Drink].[Beverages]"]} which is
     * at Product Department) get a SUCCESS response with the value present
     * but the corresponding row-header column rendered as {@code null} —
     * silent inconsistency the agent can't easily detect (saiku#790).
     *
     * <p>The check is purely segment counting (cheap, no extra olap4j roundtrip):
     * a Mondrian unique name has the shape
     * {@code [Dim].[Hier].[Level1Member].[Level2Member]...[LeafMember]}, so the
     * member's depth equals (segments - 2). The declared level's depth is its
     * 0-based index in the hierarchy's levels map; the "(All)" pseudo-level at
     * index 0 has depth 0, the first real level has depth 1, etc.
     */
    /**
     * saiku#1774 — true when EVERY supplied member sits at the same level, and that
     * level is strictly shallower than the declared axis level (i.e. they are
     * ancestors of what the axis wants to show).
     *
     * <p>Conservative by design: key-form refs ({@code [Lvl].&[Key]}) and anything
     * whose depth can't be read return false, so the caller falls through to the
     * existing strict same-level validation and nothing that used to be an error
     * quietly becomes a Descendants() query.
     */
    private static boolean allMembersAtAncestorLevel(
            List<String> members, AiSchema.Level declared, AiSchema.Hierarchy hier) {
        if (members == null || members.isEmpty()) return false;
        int expectedDepth = levelDepth(declared, hier);
        if (expectedDepth <= 0) return false; // nothing shallower than the top level
        int hasAllOffset = hierHasAllLevel(hier) ? 0 : 1;
        Integer common = null;
        for (String m : members) {
            if (m == null || m.indexOf("&[") >= 0) return false;
            int segments = countBracketedSegments(m);
            if (segments < 2) return false;
            int depth = segments - 2 - hasAllOffset;
            if (depth < 0 || depth >= expectedDepth) return false;
            if (common == null) common = depth;
            else if (common != depth) return false;
        }
        return common != null;
    }

    /** The dim/hierarchy half of {@link #validateMemberLevelMatch}, split out so the
     *  saiku#1774 ancestor path can keep enforcing it while relaxing only depth. */
    private static void validateMemberDimHierMatch(String memberRef, AiSchema.Hierarchy hier, String fieldPath) {
        String[] dimHier = firstTwoSegments(memberRef);
        if (hier == null || dimHier == null || dimHier[0] == null) return;
        String expectedDim = extractDimFromHierarchyUniqueName(hier.uniqueName);
        if (expectedDim != null && !expectedDim.equalsIgnoreCase(dimHier[0])) {
            throw new AiValidationException(
                    fieldPath,
                    "Member '" + memberRef + "' belongs to dimension '" + dimHier[0]
                            + "', but the axis declares dimension '" + expectedDim
                            + "'. Move the member into a filter on its own dimension, or supply a member from '"
                            + expectedDim + "'.",
                    null);
        }
        String expectedHier = extractHierFromHierarchyUniqueName(hier.uniqueName, expectedDim);
        if (expectedHier != null && dimHier[1] != null && !expectedHier.equalsIgnoreCase(dimHier[1])) {
            throw new AiValidationException(
                    fieldPath,
                    "Member '" + memberRef + "' belongs to hierarchy '" + dimHier[1] + "' under dimension '"
                            + dimHier[0] + "', but the axis declares hierarchy '" + expectedHier
                            + "'. Supply a member from hierarchy '" + expectedHier + "'.",
                    null);
        }
    }

    private static void validateMemberLevelMatch(
            String memberRef, AiSchema.Level declared, AiSchema.Hierarchy hier, String fieldPath) {
        if (memberRef != null && memberRef.indexOf("&[") >= 0) {
            validateMemberDimHierMatch(memberRef, hier, fieldPath);
            AiSchema.Level actual = referencedLevel(memberRef, hier);
            if (hier != null && actual != declared) {
                throw new AiValidationException(
                        fieldPath,
                        "Member '" + memberRef + "' is at level '"
                                + (actual == null ? "unknown" : actual.name)
                                + "', but the axis declares level '" + declared.name + "'. "
                                + "Use the form " + declared.uniqueName + ".&[key].",
                        null);
            }
            return;
        }

        // First two segments of the ref must match the declared dim and hier
        // (saiku#798, saiku#799). Without this, refs from a wrong dim or wrong
        // hierarchy-within-the-dim are spliced silently into the MDX and the
        // declared dim/hier/level fields are ignored.
        String[] dimHier = firstTwoSegments(memberRef);
        if (hier != null && dimHier != null && dimHier[0] != null) {
            String expectedDim = extractDimFromHierarchyUniqueName(hier.uniqueName);
            if (expectedDim != null && !expectedDim.equalsIgnoreCase(dimHier[0])) {
                throw new AiValidationException(
                        fieldPath,
                        "Member '" + memberRef + "' belongs to dimension '"
                                + dimHier[0] + "', but the axis declares dimension '"
                                + expectedDim + "'. Move the member into a filter "
                                + "on its own dimension, or supply a member from '"
                                + expectedDim + "'.",
                        null);
            }
            String expectedHier = extractHierFromHierarchyUniqueName(hier.uniqueName, expectedDim);
            if (expectedHier != null && dimHier[1] != null && !expectedHier.equalsIgnoreCase(dimHier[1])) {
                throw new AiValidationException(
                        fieldPath,
                        "Member '" + memberRef + "' belongs to hierarchy '"
                                + dimHier[1] + "' under dimension '" + dimHier[0]
                                + "', but the axis declares hierarchy '" + expectedHier
                                + "'. Supply a member from hierarchy '" + expectedHier + "'.",
                        null);
            }
        }

        int segments = countBracketedSegments(memberRef);
        if (segments < 2) {
            // A bracketed ref needs at least [Dim].[Member] or
            // [Dim].[Hier].[Member]; a single-segment ref ([Product]) is the
            // dimension itself, not a member. Reject with a clearer message
            // than the depth-mismatch path would emit (depth -1 is mechanically
            // correct but cryptic).
            throw new AiValidationException(
                    fieldPath,
                    "Member '" + memberRef + "' is the dimension itself, not a member. "
                            + "Member refs need at least [Dim].[Member] or [Dim].[Hier].[Member].",
                    null);
        }
        int expectedDepth = levelDepth(declared, hier);
        if (expectedDepth < 0) return;
        // member depth = segments - 2 (dim + hier prefix), with one extra
        // adjustment if the hierarchy has no (All) level. Mondrian hierarchies
        // declared with hasAll=false (e.g. FoodMart's [Time].[Time] with
        // levels [Year, Quarter, Month]) put Year at depth 0, so a 3-segment
        // [Time].[Time].[1997] ref must resolve to depth 0, not depth 1.
        // See saiku#807.
        int hasAllOffset = hierHasAllLevel(hier) ? 0 : 1;
        int actualDepth = segments - 2 - hasAllOffset;
        if (actualDepth != expectedDepth) {
            String actualLevelName = levelNameAtDepth(hier, actualDepth);
            throw new AiValidationException(
                    fieldPath,
                    "Member '" + memberRef + "' is at level '"
                            + (actualLevelName == null ? "depth " + actualDepth : actualLevelName)
                            + "', but the axis declares level '" + declared.name + "'. "
                            + "Either change the declared level to match the member, or supply a member "
                            + "at the declared level.",
                    null);
        }
    }

    /**
     * The level that a member reference is at. {@code [Dim].[Hier].[Level].&[key]} names its level, and
     * otherwise each segment goes one level down. {@code null} if that is not a known level, for
     * example in a parent-child hierarchy.
     */
    private static AiSchema.Level referencedLevel(String memberRef, AiSchema.Hierarchy hier) {
        if (memberRef == null || hier == null) return null;
        List<String> segments = new ArrayList<>();
        java.util.regex.Matcher m = MEMBER_REF_SEGMENT.matcher(memberRef);
        while (m.find()) segments.add(m.group());
        if (segments.size() < 3) return null;
        List<String> below = segments.subList(2, segments.size());
        List<AiSchema.Level> levels = new ArrayList<>(hier.levels.values());

        int depth = below.size() - (hierHasAllLevel(hier) ? 0 : 1);
        String first = below.get(0);
        if (below.size() > 1 && !first.startsWith("&")) {
            String name = first.substring(1, first.length() - 1);
            for (int i = 0; i < levels.size(); i++) {
                if (name.equalsIgnoreCase(levels.get(i).name)) {
                    // Each name after the first member goes down one level. More keys are parts of a key.
                    long names = below.stream()
                            .skip(2)
                            .filter(x -> !x.startsWith("&"))
                            .count();
                    depth = i + (int) names;
                    break;
                }
            }
        }
        return depth >= 0 && depth < levels.size() ? levels.get(depth) : null;
    }

    /** Refuse a member of a PII level, whatever level the axis or filter declares. */
    private static void checkMembersForPii(List<String> members, AiSchema.Hierarchy hier, String fieldPath) {
        if (members == null || hier == null || hier.levels.values().stream().noneMatch(l -> l.pii)) return;
        for (int i = 0; i < members.size(); i++) {
            String ref = members.get(i);
            // Other references get their own error later on.
            if (ref == null || !MEMBER_REF_PATTERN.matcher(ref).matches() || countBracketedSegments(ref) < 3) continue;
            AiSchema.Level level = referencedLevel(ref, hier);
            if (level == null || level.pii) {
                throw piiRefusal(fieldPath + ".members[" + i + "]", "Member reference " + (i + 1));
            }
        }
    }

    /** Return the content of the LAST bracketed segment of a member ref,
     *  lowercased, with the leading {@code &} stripped if present.
     *  Used by the filter dedupe (saiku#804): two refs that share the same
     *  leaf segment within one filter's members[] resolve to the same
     *  member (because filter members are constrained to a single level).
     *
     *  Examples:
     *    [Time].[Time].[1997]               → "1997"
     *    [Time].[Time].[Year].&[1997]       → "1997"
     *    [Promotion].[Media Type].[No Media] → "no media"
     */
    private static String lastBracketSegmentLower(String ref) {
        if (ref == null) return "";
        int close = ref.lastIndexOf(']');
        if (close < 0) return ref.toLowerCase(java.util.Locale.ROOT);
        int open = ref.lastIndexOf('[', close - 1);
        if (open < 0) return ref.toLowerCase(java.util.Locale.ROOT);
        return ref.substring(open + 1, close).toLowerCase(java.util.Locale.ROOT);
    }

    private static String firstBracketedSegment(String ref) {
        if (ref == null) return null;
        int open = ref.indexOf('[');
        if (open < 0) return null;
        int close = ref.indexOf(']', open + 1);
        if (close < 0) return null;
        return ref.substring(open + 1, close);
    }

    private static String extractDimFromHierarchyUniqueName(String hierUniqueName) {
        if (hierUniqueName == null) return null;
        // Pattern: [Dim].[Hier]  OR  [Dim] when hier name == dim name.
        int open = hierUniqueName.indexOf('[');
        if (open < 0) return null;
        int close = hierUniqueName.indexOf(']', open + 1);
        if (close < 0) return null;
        return hierUniqueName.substring(open + 1, close);
    }

    /** Returns the hierarchy name from a "[Dim].[Hier]" unique name, or null
     *  when the hier name equals the dim name (Mondrian "default hierarchy"
     *  convention with single-segment unique names). */
    private static String extractHierFromHierarchyUniqueName(String hierUniqueName, String dimName) {
        if (hierUniqueName == null) return null;
        int firstClose = hierUniqueName.indexOf(']');
        if (firstClose < 0) return null;
        int dot = hierUniqueName.indexOf('.', firstClose);
        if (dot < 0) return dimName; // single-segment form
        int open = hierUniqueName.indexOf('[', dot);
        int close = hierUniqueName.indexOf(']', open + 1);
        if (open < 0 || close < 0) return dimName;
        return hierUniqueName.substring(open + 1, close);
    }

    /** Returns the first and (optionally) second bracketed segments of a
     *  member ref. Second segment is null when there's only one. */
    private static String[] firstTwoSegments(String ref) {
        if (ref == null) return null;
        int o1 = ref.indexOf('[');
        if (o1 < 0) return null;
        int c1 = ref.indexOf(']', o1 + 1);
        if (c1 < 0) return null;
        String first = ref.substring(o1 + 1, c1);
        int o2 = ref.indexOf('[', c1 + 1);
        if (o2 < 0) return new String[] {first, null};
        int c2 = ref.indexOf(']', o2 + 1);
        if (c2 < 0) return new String[] {first, null};
        return new String[] {first, ref.substring(o2 + 1, c2)};
    }

    private static int countBracketedSegments(String ref) {
        if (ref == null) return 0;
        int n = 0;
        int depth = 0;
        for (int i = 0; i < ref.length(); i++) {
            char c = ref.charAt(i);
            if (c == '[') {
                if (depth == 0) n++;
                depth++;
            } else if (c == ']') {
                depth--;
            }
        }
        return n;
    }

    private static int levelDepth(AiSchema.Level target, AiSchema.Hierarchy hier) {
        if (hier == null || target == null) return -1;
        int i = 0;
        for (AiSchema.Level l : hier.levels.values()) {
            if (l == target) return i;
            i++;
        }
        return -1;
    }

    /** True when the hierarchy's first level is the (All) level. Used to
     *  offset the segments→depth conversion for hierarchies declared with
     *  hasAll=false (saiku#807). */
    private static boolean hierHasAllLevel(AiSchema.Hierarchy hier) {
        if (hier == null || hier.levels.isEmpty()) return false;
        AiSchema.Level first = hier.levels.values().iterator().next();
        return first != null && first.name != null && first.name.equalsIgnoreCase("(All)");
    }

    private static String levelNameAtDepth(AiSchema.Hierarchy hier, int depth) {
        if (hier == null || depth < 0) return null;
        int i = 0;
        for (AiSchema.Level l : hier.levels.values()) {
            if (i == depth) return l.name;
            i++;
        }
        return null;
    }

    /** Strict member-reference syntax: one or more bracketed identifiers
     *  separated by dots, optional {@code &} key prefix on any segment.
     *  Examples that match:
     *    {@code [Foo]}
     *    {@code [Foo].[Bar]}
     *    {@code [Time].[Time].[Year].&[1997]}
     *  Examples that do NOT (and are rejected as MDX-injection attempts):
     *    {@code [Foo], Crossjoin(...)} — embeds a function call
     *    {@code [Foo] + [Bar]} — embeds an operator
     *    {@code Foo} — bare identifier (must be bracketed) */
    private static final java.util.regex.Pattern MEMBER_REF_PATTERN =
            java.util.regex.Pattern.compile("^\\s*\\[[^\\[\\]]*\\](\\s*\\.\\s*&?\\[[^\\[\\]]*\\])*\\s*$");

    private static final java.util.regex.Pattern MEMBER_REF_SEGMENT =
            java.util.regex.Pattern.compile("&?\\[[^\\[\\]]*\\]");

    /**
     * Reject anything that isn't a strict member-reference shape. Prevents
     * agent-supplied strings from injecting arbitrary MDX through {@code
     * members[]} entries (see saiku#786).
     */
    static void validateMemberRef(String memberRef, String fieldPath) {
        if (memberRef == null || !MEMBER_REF_PATTERN.matcher(memberRef).matches()) {
            throw new AiValidationException(
                    fieldPath,
                    "Member references must be bracketed-dot-separated identifiers "
                            + "(e.g. [Foo].[Bar] or [Foo].&[Bar]). "
                            + "Embedded MDX expressions are not allowed in members[].",
                    null);
        }
    }

    /**
     * Reject requests whose filters target a hierarchy already on rows or
     * columns. Mondrian rejects such MDX at parse time with
     * "Hierarchy '...' appears in more than one independent axis", which
     * would otherwise leak as a 500 EXECUTION_ERROR (see saiku#784).
     *
     * <p>The agent's recovery is to either move the filter members onto the
     * axis selection's {@code members[]}, or filter on a different
     * hierarchy/dimension.
     */
    private void validateNoAxisFilterHierarchyOverlap(AiQueryRequest req, AiSchema schema) {
        if (req.getFilters() == null || req.getFilters().isEmpty()) return;
        java.util.Set<String> axisHierarchies = new java.util.LinkedHashSet<>();
        collectAxisHierarchies(req.getRows(), schema, "rows", axisHierarchies);
        collectAxisHierarchies(req.getColumns(), schema, "columns", axisHierarchies);
        for (int i = 0; i < req.getFilters().size(); i++) {
            AiFilterSelection f = req.getFilters().get(i);
            String fieldPath = "filters[" + i + "]";
            AiAxisSelection probe = new AiAxisSelection(f.getDimension(), f.getHierarchy(), f.getLevel());
            AiSchema.Hierarchy h = lookupHierarchy(probe, schema, fieldPath);
            if (axisHierarchies.contains(h.uniqueName)) {
                throw new AiValidationException(
                        fieldPath + ".hierarchy",
                        "Hierarchy '" + h.name + "' is already on the rows/columns axis. "
                                + "Mondrian rejects the same hierarchy on two independent axes. "
                                + "Either move the filter members onto the axis selection's `members[]`, "
                                + "or filter on a different hierarchy/dimension.",
                        null);
            }
        }
    }

    private void collectAxisHierarchies(
            List<AiAxisSelection> axes, AiSchema schema, String fieldPrefix, java.util.Set<String> out) {
        if (axes == null) return;
        for (int i = 0; i < axes.size(); i++) {
            AiSchema.Hierarchy h = lookupHierarchy(axes.get(i), schema, fieldPrefix + "[" + i + "]");
            out.add(h.uniqueName);
        }
    }

    /**
     * Reject exact-duplicate axis selections (same dimension + hierarchy +
     * level + members[]). Mondrian doesn't dedupe them — the result has the
     * row/column emitted twice, which is useless and confusing for the agent
     * (saiku#797). Companion to the same-hierarchy-twice filter check and
     * the duplicate-measures check.
     */
    private static void rejectDuplicateAxisEntries(List<AiAxisSelection> axes, String fieldPrefix) {
        if (axes == null || axes.size() < 2) return;
        java.util.Map<String, Integer> seen = new java.util.LinkedHashMap<>();
        for (int i = 0; i < axes.size(); i++) {
            AiAxisSelection a = axes.get(i);
            if (a == null) continue;
            String sig = axisSignature(a);
            Integer prev = seen.put(sig, i);
            if (prev != null) {
                throw new AiValidationException(
                        fieldPrefix,
                        "Duplicate axis selection at " + fieldPrefix + "[" + prev
                                + "] and " + fieldPrefix + "[" + i + "]. "
                                + "Each row/column axis entry should be unique.",
                        null);
            }
        }
    }

    private static String axisSignature(AiAxisSelection a) {
        StringBuilder s = new StringBuilder();
        s.append(AiSchema.key(a.getDimension())).append('|');
        s.append(AiSchema.key(a.getHierarchy())).append('|');
        s.append(AiSchema.key(a.getLevel())).append('|');
        if (a.getMembers() != null) {
            for (String m : a.getMembers()) {
                s.append(m == null ? "" : m).append(',');
            }
        }
        return s.toString();
    }

    /** saiku#775: validate the named-sets shape before MDX emission.
     *  Catches missing fields and duplicate names up-front so the agent
     *  gets a clean 400 instead of Mondrian's "name already defined" or
     *  syntax-error surface.
     *
     *  <p>saiku#2541: both the name and expression reach {@code WITH SET ...
     *  AS (...)}. Names must be identifiers. Expressions refuse statement
     *  keywords, string-to-MDX and global schema lookups, comments and unbalanced delimiters;
     *  references are checked against the schema; and any hierarchy containing
     *  a PII level is refused before anything reaches Mondrian. */
    private static void validateNamedSets(AiQueryRequest req, AiSchema schema) {
        List<AiNamedSet> sets = req.getNamedSets();
        if (sets == null || sets.isEmpty()) return;
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        java.util.Set<String> earlier = new java.util.HashSet<>();
        for (int i = 0; i < sets.size(); i++) {
            AiNamedSet ns = sets.get(i);
            if (ns == null) {
                throw new AiValidationException("namedSets[" + i + "]", "namedSets entry must not be null", null);
            }
            String n = ns.getName();
            if (n == null || n.isBlank()) {
                throw new AiValidationException(
                        "namedSets[" + i + "].name", "namedSets entry requires a non-blank 'name'.", null);
            }
            // Names are identifiers, never MDX fragments. Accept the legacy
            // [Name] spelling, but validate its contents before emission.
            String identifier = namedSetIdentifier(n, "namedSets[" + i + "].name");
            String e = ns.getExpression();
            if (e == null || e.isBlank()) {
                throw new AiValidationException(
                        "namedSets[" + i + "].expression",
                        "namedSets entry '" + n + "' requires a non-blank 'expression' (raw MDX set).",
                        null);
            }
            if (!seen.add(AiSchema.key(identifier))) {
                throw new AiValidationException(
                        "namedSets[" + i + "].name",
                        "Duplicate named-set name '" + n + "'. Each entry in namedSets[] must use a unique name.",
                        null);
            }
            validateNamedSetExpression(n, e, "namedSets[" + i + "].expression", earlier, schema);
            earlier.add(AiSchema.key(identifier));
        }
    }

    private static String namedSetIdentifier(String name, String fieldPath) {
        String identifier = name.startsWith("[") && name.endsWith("]") ? name.substring(1, name.length() - 1) : name;
        if (identifier.length() < 1
                || identifier.length() > 64
                || identifier.isBlank()
                || !identifier.matches("[A-Za-z0-9 _-]+")) {
            throw namedSetError(
                    fieldPath,
                    "Named-set name must be 1–64 letters, digits, spaces, underscores or hyphens, "
                            + "optionally surrounded by one pair of brackets.");
        }
        return identifier;
    }

    /** saiku#2541: MDX keywords a set expression may never contain. A set
     *  expression is a set, not a statement: it can never declare a member
     *  ({@code MEMBER}), open or join another query ({@code SELECT},
     *  {@code WITH}, {@code FROM}, {@code WHERE}), or define anything
     *  ({@code CREATE}, {@code DROP}, {@code SET}, {@code DIMENSION}).
     *  Matching is whole-word and case-insensitive, OUTSIDE bracketed
     *  identifiers and string literals — so {@code .CurrentMember},
     *  {@code .Members} and {@code [Measures].[X]} are untouched. */
    private static final java.util.Set<String> NAMED_SET_BANNED_KEYWORDS = new java.util.HashSet<>(
            java.util.Arrays.asList("MEMBER", "SET", "SELECT", "WITH", "FROM", "WHERE", "CREATE", "DROP", "DIMENSION"));

    /** saiku#2541: validate one named-set expression before it is
     *  concatenated into {@code WITH SET [name] AS (...)}. Three passes:
     *
     *  <ol>
     *    <li><b>Structural.</b> A token walk (skipping bracketed identifiers
     *        and quoted string literals) refuses MDX comments ({@code --},
     *        {@code /*}, {@code //}), statement keywords, semicolons, and
     *        unbalanced parentheses or braces. The issue's injection closes
     *        the set with a leading {@code )}) and appends a {@code MEMBER}
     *        — both trips fire.</li>
     *    <li><b>Reference.</b> Every dot-joined identifier chain, bracketed or bare, must resolve:
     *        the leading identifier is a known dimension (canonical or
     *        alias), the {@code [Measures]} hierarchy, or an earlier named
     *        set in the same request (single-identifier reference).
     *        Unresolved references get the converter's usual teaching
     *        message instead of a Mondrian syntax error.</li>
     *    <li><b>PII.</b> A chain that may resolve to a hierarchy containing a
     *        PII level, or to a PII measure, is refused. Navigation can reach
     *        levels not named literally in the expression.</li>
     *  </ol> */
    private static void validateNamedSetExpression(
            String name, String expression, String fieldPath, java.util.Set<String> earlierSetNames, AiSchema schema) {
        int parenDepth = 0;
        int braceDepth = 0;
        List<NamedSetToken> tokens = new ArrayList<>();
        int len = expression.length();
        for (int i = 0; i < len; i++) {
            char c = expression.charAt(i);
            if (Character.isWhitespace(c)) continue;
            if (c == '[') {
                int close = findBracketIdentifierEnd(expression, i);
                if (close < 0) {
                    throw namedSetError(
                            fieldPath,
                            "Named set '" + name
                                    + "' has an unterminated '[' — bracketed identifiers must close with ']'.");
                }
                tokens.add(new NamedSetToken(expression.substring(i + 1, close).replace("]]", "]"), true, true));
                i = close;
                continue;
            }
            if (c == '"' || c == '\'') {
                // String literal: everything until the matching quote is data.
                // Doubled quote is the MDX escape.
                int j = i + 1;
                while (j < len) {
                    if (expression.charAt(j) == c) {
                        if (j + 1 < len && expression.charAt(j + 1) == c) {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                if (j >= len) {
                    throw namedSetError(
                            fieldPath,
                            "Named set '" + name + "' has an unterminated string literal — quotes must balance.");
                }
                tokens.add(new NamedSetToken("string literal", false, false));
                i = j;
                continue;
            }
            if (Character.isLetterOrDigit(c) || c == '_') {
                int end = i + 1;
                while (end < len
                        && (Character.isLetterOrDigit(expression.charAt(end)) || expression.charAt(end) == '_')) {
                    end++;
                }
                String word = expression.substring(i, end);
                checkNamedSetWord(name, word, fieldPath);
                tokens.add(new NamedSetToken(word, true, false));
                i = end - 1;
                continue;
            }
            if (c == '-') {
                if (i + 1 < len && expression.charAt(i + 1) == '-') {
                    throw namedSetError(
                            fieldPath,
                            "Named set '" + name
                                    + "' contains an MDX comment (--). Comments are not allowed in expressions.");
                }
            } else if (c == '/') {
                if (i + 1 < len && (expression.charAt(i + 1) == '*' || expression.charAt(i + 1) == '/')) {
                    throw namedSetError(
                            fieldPath,
                            "Named set '" + name
                                    + "' contains an MDX comment (/* or //). Comments are not allowed in expressions.");
                }
            } else if (c == ';') {
                throw namedSetError(
                        fieldPath,
                        "Named set '" + name
                                + "' contains a ';' — a set expression is a single MDX set, not a statement.");
            } else if (c == '(') {
                parenDepth++;
            } else if (c == ')') {
                parenDepth--;
                if (parenDepth < 0) {
                    throw namedSetError(
                            fieldPath,
                            "Named set '" + name
                                    + "' has unbalanced parentheses — a ')' closes the set boundary before the "
                                    + "expression itself ends, which can inject MDX.");
                }
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}') {
                braceDepth--;
                if (braceDepth < 0) {
                    throw namedSetError(
                            fieldPath,
                            "Named set '" + name
                                    + "' has unbalanced braces — a '}' closes the set boundary before the "
                                    + "expression itself ends, which can inject MDX.");
                }
            }
            tokens.add(new NamedSetToken(String.valueOf(c), false, false));
        }
        if (parenDepth != 0 || braceDepth != 0) {
            throw namedSetError(
                    fieldPath,
                    "Named set '" + name
                            + "' has unbalanced delimiters — the expression must leave parentheses and braces "
                            + "exactly where it found them (balanced () and {}). "
                            + "An expression that closes the set early can append its own MEMBER definitions.");
        }
        resolveNamedSetReferences(
                name, namedSetReferenceChains(name, tokens, fieldPath), fieldPath, earlierSetNames, schema);
    }

    /** saiku#2541: whole-word keyword check for the token walk above. */
    private static void checkNamedSetWord(String name, String word, String fieldPath) {
        String upper = word.toUpperCase(java.util.Locale.ROOT);
        if (NAMED_SET_BANNED_KEYWORDS.contains(upper) || upper.startsWith("STRTO") || upper.equals("DIMENSIONS")) {
            throw namedSetError(
                    fieldPath,
                    "Named set '" + name
                            + "' contains the MDX keyword " + upper
                            + " — a set expression is a set over members of the typed fields, not a statement. "
                            + "Select members with rows/columns/filters instead.");
        }
    }

    private static final class NamedSetToken {
        final String text;
        final boolean identifier;
        final boolean bracketed;

        NamedSetToken(String text, boolean identifier, boolean bracketed) {
            this.text = text;
            this.identifier = identifier;
            this.bracketed = bracketed;
        }
    }

    /** A bare identifier is a schema reference unless it is a function call,
     *  an operator/constant, or a property of the chain before it. Member-key
     *  fragments are data, not references, including compound .&[key] keys. */
    private static List<List<String>> namedSetReferenceChains(
            String name, List<NamedSetToken> tokens, String fieldPath) {
        List<List<String>> chains = new ArrayList<>();
        for (int i = 0; i < tokens.size(); i++) {
            NamedSetToken token = tokens.get(i);
            if (!token.identifier) continue;
            boolean dotted = i > 0 && isNamedSetSymbol(tokens.get(i - 1), ".");
            boolean call = i + 1 < tokens.size() && isNamedSetSymbol(tokens.get(i + 1), "(");
            if (token.text.equalsIgnoreCase("Levels") && call && !dotted && !token.bracketed) {
                throw namedSetError(
                        fieldPath,
                        "Named set '" + name
                                + "' uses global Levels(...) lookup — select a hierarchy with typed fields instead.");
            }
            if (call && !dotted && !token.bracketed) continue;
            if (dotted && isPropertyAfterHierarchyLevels(tokens, i)) continue;
            boolean followedByDot = i + 1 < tokens.size() && isNamedSetSymbol(tokens.get(i + 1), ".");
            if (!dotted && !followedByDot && !token.bracketed && isNamedSetConstant(token.text)) continue;
            List<String> chain = new ArrayList<>();
            chain.add(token.text);
            int end = i;
            while (end + 2 < tokens.size() && isNamedSetSymbol(tokens.get(end + 1), ".")) {
                if (isNamedSetSymbol(tokens.get(end + 2), "&")) {
                    // Consume the entire key, including repeated .&[key] fragments.
                    int key = end + 3;
                    if (key < tokens.size() && tokens.get(key).identifier) {
                        end = key;
                        while (end + 3 < tokens.size()
                                && isNamedSetSymbol(tokens.get(end + 1), ".")
                                && isNamedSetSymbol(tokens.get(end + 2), "&")
                                && tokens.get(end + 3).identifier) {
                            end += 3;
                        }
                    }
                    break;
                }
                if (!tokens.get(end + 2).identifier) break;
                chain.add(tokens.get(end + 2).text);
                end += 2;
            }
            chains.add(chain);
            i = end;
        }
        return chains;
    }

    private static boolean isNamedSetConstant(String word) {
        if (word.chars().allMatch(Character::isDigit)) return true;
        return java.util.Set.of(
                        "ALL", "AND", "OR", "NOT", "XOR", "IS", "EMPTY", "NULL", "TRUE", "FALSE", "ASC", "DESC", "BASC",
                        "BDESC")
                .contains(word.toUpperCase(java.util.Locale.ROOT));
    }

    private static boolean isNamedSetSymbol(NamedSetToken token, String symbol) {
        return !token.identifier && token.text.equals(symbol);
    }

    /** The property after <Hierarchy>.Levels(n).Members belongs to the
     *  already checked hierarchy reference, not to a new global name. */
    private static boolean isPropertyAfterHierarchyLevels(List<NamedSetToken> tokens, int index) {
        if (index < 3 || !isNamedSetSymbol(tokens.get(index - 1), ".") || !isNamedSetSymbol(tokens.get(index - 2), ")"))
            return false;
        int depth = 1;
        int open = index - 3;
        for (; open >= 0; open--) {
            if (isNamedSetSymbol(tokens.get(open), ")")) depth++;
            if (isNamedSetSymbol(tokens.get(open), "(")) depth--;
            if (depth == 0) break;
        }
        return open >= 3
                && tokens.get(open - 1).identifier
                && tokens.get(open - 1).text.equalsIgnoreCase("Levels")
                && isNamedSetSymbol(tokens.get(open - 2), ".")
                && tokens.get(open - 3).identifier;
    }

    /** Index of the ']' closing the bracketed identifier that opens at
     *  {@code open}, honouring Mondrian's ]] escape, or -1 when unterminated. */
    private static int findBracketIdentifierEnd(String expression, int open) {
        int i = open + 1;
        int len = expression.length();
        while (i < len) {
            if (expression.charAt(i) == ']') {
                if (i + 1 < len && expression.charAt(i + 1) == ']') {
                    i += 2;
                    continue;
                }
                return i;
            }
            i++;
        }
        return -1;
    }

    /** Resolve leading identifiers and conservatively check each referenced
     *  hierarchy for PII. Deeper segments may be members or keys. */
    private static void resolveNamedSetReferences(
            String name,
            List<List<String>> chains,
            String fieldPath,
            java.util.Set<String> earlierSetNames,
            AiSchema schema) {
        for (List<String> chain : chains) {
            String first = chain.get(0);
            if (AiSchema.key(first).equals("measures")) {
                if (chain.size() >= 2) {
                    AiSchema.Measure m = lookupMeasureOrNull(chain.get(1), schema);
                    if (m != null && m.pii) {
                        throw piiRefusal(fieldPath, "Measure '" + m.name + "'");
                    }
                    if (m != null) continue;
                    if (!isNamedSetHierarchyProperty(chain.get(1))) {
                        throw namedSetError(
                                fieldPath,
                                "Named set '" + name + "' references unknown measure '" + chain.get(1) + "'.");
                    }
                }
                for (AiSchema.Measure m : schema.measures.values()) {
                    if (m.pii) throw piiRefusal(fieldPath, "Measure '" + m.name + "'");
                }
                continue;
            }
            AiSchema.Dimension d = lookupDimensionOrNull(first, schema);
            if (d == null) {
                // Mondrian also accepts a hierarchy name without its dimension
                // (Customers.Name.Members). Check every matching hierarchy; an
                // ambiguous name must be safe in every possible resolution.
                boolean hierarchyFound = false;
                for (AiSchema.Dimension dimension : schema.dimensions.values()) {
                    AiSchema.Hierarchy hierarchy = dimension.hierarchies.get(AiSchema.key(first));
                    if (hierarchy == null) {
                        String alias = dimension.hierarchyAliases.get(AiSchema.key(first));
                        if (alias != null) hierarchy = dimension.hierarchies.get(alias);
                    }
                    if (hierarchy != null) {
                        hierarchyFound = true;
                        rejectPiiHierarchy(hierarchy, fieldPath);
                    }
                }
                if (hierarchyFound) continue;
                // A single bare identifier may be a named set defined earlier
                // in the same request (TopCount([First], 5, ...)). Anything
                // else is a typo'd or injected reference — teach, don't guess.
                if (chain.size() >= 2 || !earlierSetNames.contains(AiSchema.key(first))) {
                    throw namedSetError(
                            fieldPath,
                            "Named set '" + name
                                    + "' references unknown dimension or set '" + first
                                    + "'. Every reference must resolve "
                                    + "against the cube's dimensions (canonical or display name), the [Measures] "
                                    + "hierarchy, or a named set defined earlier in the same request.");
                }
                continue;
            }
            if (chain.size() < 2) {
                // A bare dimension may select any of its hierarchies.
                for (AiSchema.Hierarchy hierarchy : d.hierarchies.values()) {
                    rejectPiiHierarchy(hierarchy, fieldPath);
                }
                continue;
            }
            AiSchema.Hierarchy h = d.hierarchies.get(AiSchema.key(chain.get(1)));
            if (h == null) {
                String t = d.hierarchyAliases.get(AiSchema.key(chain.get(1)));
                if (t != null) h = d.hierarchies.get(t);
            }
            if (h != null) {
                rejectPiiHierarchy(h, fieldPath);
            } else {
                // Second segment is not a hierarchy: level shorthand
                // ([Time].[Year]) or a member. It may resolve in any hierarchy.
                for (AiSchema.Hierarchy h2 : d.hierarchies.values()) {
                    rejectPiiHierarchy(h2, fieldPath);
                }
            }
        }
    }

    private static boolean isNamedSetHierarchyProperty(String name) {
        return java.util.Set.of(
                        "members",
                        "allmembers",
                        "currentmember",
                        "children",
                        "firstchild",
                        "lastchild",
                        "defaultmember")
                .contains(AiSchema.key(name));
    }

    private static void rejectPiiHierarchy(AiSchema.Hierarchy hierarchy, String fieldPath) {
        // Navigation from a safe level can reach every level in its hierarchy.
        // Refuse it until expressions have a parser that can prove otherwise.
        for (AiSchema.Level level : hierarchy.levels.values()) {
            if (level.pii) throw piiRefusal(fieldPath, "Level '" + level.name + "'");
        }
    }

    /** Canonical-or-alias dimension lookup that returns {@code null} instead of
     *  throwing, so the named-set pass never pre-empts the ordinary
     *  "Unknown dimension" self-correction error with a wrong field pointer. */
    private static AiSchema.Dimension lookupDimensionOrNull(String name, AiSchema schema) {
        if (name == null || name.isEmpty()) return null;
        String k = AiSchema.key(name);
        AiSchema.Dimension d = schema.dimensions.get(k);
        if (d == null) {
            String aliasTarget = schema.dimensionAliases.get(k);
            if (aliasTarget != null) d = schema.dimensions.get(aliasTarget);
        }
        return d;
    }

    private static AiValidationException namedSetError(String field, String message) {
        return new AiValidationException(field, message, null);
    }

    /** Emit a validated named-set identifier as exactly one bracketed name. */
    private static String bracketName(String n) {
        return "[" + namedSetIdentifier(n, "namedSets[].name") + "]";
    }

    /**
     * saiku#1918 (17a, CWE-359) — refuse a request that puts a {@code saiku.semantic.pii=true}
     * measure or level on ANY axis: {@code measures[]}, {@code rows[]}, {@code columns[]} or
     * {@code filters[]}.
     *
     * <p><b>Why this exists.</b> {@link AiSchema#toAgentView()} already redacts a PII level's
     * display name, description, synonyms and sample members out of the {@code /ai/schema}
     * response, and the drillthrough path has always refused a PII {@code returns=} column. But
     * the redaction was only cosmetic: the level's {@code name} and {@code uniqueName} are kept on
     * purpose (the agent needs the schema's shape), and both are exactly what {@code rows[].level}
     * takes. So a PII level stayed fully queryable — via {@code GET /ai/members/search}, as a
     * query axis on {@code /ai/query}, and over MCP {@code search_members} — and every member
     * caption came back per-person. Schema redaction that leaves the axis queryable is not a
     * control, it is a suggestion, and the "aggregated egress" contract was quietly a per-person
     * one on a PII axis.
     *
     * <p><b>What is refused.</b> Any axis entry whose resolved measure / level carries
     * {@code pii=true}. A PII level is refused even when the request only names it as a filter
     * (an {@code in}-filter over a PII level is a per-person selection, and its row header
     * echoes the caption back), and even when it appears on {@code columns} rather than
     * {@code rows}. The check is deliberately name-based over the whole request rather than
     * per-axis so no future axis type can be forgotten.
     *
     * <p><b>Resolution rules.</b> Canonical and display-name aliases both resolve here (same
     * lookup path the axis builders use), so an alias cannot be used to slip past the gate. A name
     * that does not resolve at all is NOT a PII refusal — it is left to the existing
     * "Unknown dimension/level" validation, which produces a better self-correction error than a
     * PII verdict would.
     *
     * <p><b>Escape hatch.</b> None at the AI layer, deliberately: the whole point of the annotation
     * is that a deployment author says "this column is personal data, don't let the agent read
     * it". An operator who genuinely wants an agent to aggregate a PII column should expose a
     * derived, non-PII measure over it instead of re-opening this gate.
     */
    private static void validatePiiPolicy(AiQueryRequest req, AiSchema schema) {
        if (req.getMeasures() != null) {
            for (int i = 0; i < req.getMeasures().size(); i++) {
                AiMeasureSelection m = req.getMeasures().get(i);
                if (m == null) continue;
                AiSchema.Measure resolved = lookupMeasureOrNull(m.getName(), schema);
                if (resolved != null && resolved.pii) {
                    throw piiRefusal("measures[" + i + "].name", "Measure '" + resolved.name + "'");
                }
            }
        }
        checkAxisForPii(req.getRows(), schema, "rows");
        checkAxisForPii(req.getColumns(), schema, "columns");
        if (req.getOrder() != null) {
            for (int i = 0; i < req.getOrder().size(); i++) {
                AiOrderBy o = req.getOrder().get(i);
                if (o == null) continue;
                AiSchema.Measure resolved = lookupMeasureOrNull(o.getBy(), schema);
                if (resolved != null && resolved.pii) {
                    throw piiRefusal("order[" + i + "].by", "Measure '" + resolved.name + "'");
                }
            }
        }
        if (req.getFilters() != null) {
            for (int i = 0; i < req.getFilters().size(); i++) {
                AiFilterSelection f = req.getFilters().get(i);
                if (f == null) continue;
                String fieldPath = "filters[" + i + "]";
                AiSchema.Level lvl = resolveLevelPiiAware(f.getDimension(), f.getHierarchy(), f.getLevel(), schema);
                if (lvl != null && lvl.pii) {
                    throw piiRefusal(fieldPath + ".level", "Level '" + lvl.name + "'");
                }
                checkMembersForPii(
                        f.getMembers(),
                        resolveHierarchyPiiAware(f.getDimension(), f.getHierarchy(), schema),
                        fieldPath);
            }
        }
    }

    private static void checkAxisForPii(List<AiAxisSelection> axes, AiSchema schema, String fieldPrefix) {
        if (axes == null) return;
        for (int i = 0; i < axes.size(); i++) {
            AiAxisSelection a = axes.get(i);
            if (a == null) continue;
            String fieldPath = fieldPrefix + "[" + i + "]";
            AiSchema.Level lvl = resolveLevelPiiAware(a.getDimension(), a.getHierarchy(), a.getLevel(), schema);
            if (lvl != null && lvl.pii) {
                throw piiRefusal(fieldPath + ".level", "Level '" + lvl.name + "'");
            }
            checkMembersForPii(
                    a.getMembers(), resolveHierarchyPiiAware(a.getDimension(), a.getHierarchy(), schema), fieldPath);
        }
    }

    /**
     * Alias-aware level resolution for the PII pass, returning {@code null} instead of throwing.
     *
     * <p>Deliberately a near-copy of {@link #lookupHierarchy} + {@link #lookupLevelOnHierarchy} —
     * and deliberately NOT of the quieter {@link #resolveLevel(String, String, String, AiSchema)}
     * helper used by the required-filters pre-flight. That helper reads the canonical dimension and
     * level maps only, so it does not see a level's <em>display-name</em> alias. Reusing it here
     * would have made "Customer Name" a one-word bypass for the annotated "Full Name", which is
     * precisely the shape the gate exists to close. A gate that resolves names by a different rule
     * than the path it guards is not a gate.
     */
    private static AiSchema.Level resolveLevelPiiAware(
            String dimName, String hierName, String levelName, AiSchema schema) {
        if (levelName == null || levelName.isEmpty()) return null;
        AiSchema.Hierarchy h = resolveHierarchyPiiAware(dimName, hierName, schema);
        if (h == null) return null;
        String lk = AiSchema.key(levelName);
        AiSchema.Level l = h.levels.get(lk);
        if (l == null) {
            String t = h.levelAliases.get(lk);
            if (t != null) l = h.levels.get(t);
        }
        return l;
    }

    private static AiSchema.Hierarchy resolveHierarchyPiiAware(String dimName, String hierName, AiSchema schema) {
        if (dimName == null || dimName.isEmpty()) return null;
        String dimK = AiSchema.key(dimName);
        AiSchema.Dimension d = schema.dimensions.get(dimK);
        if (d == null) {
            String t = schema.dimensionAliases.get(dimK);
            if (t != null) d = schema.dimensions.get(t);
        }
        if (d == null) return null;
        AiSchema.Hierarchy h;
        if (hierName == null || hierName.isEmpty()) {
            if (d.hierarchies.size() != 1) return null;
            h = d.hierarchies.values().iterator().next();
        } else {
            String hk = AiSchema.key(hierName);
            h = d.hierarchies.get(hk);
            if (h == null) {
                String t = d.hierarchyAliases.get(hk);
                if (t != null) h = d.hierarchies.get(t);
            }
        }
        return h;
    }

    /** Canonical-or-alias measure lookup that returns {@code null} instead of throwing, so the
     *  PII pass never pre-empts the ordinary "Unknown measure" self-correction error. */
    private static AiSchema.Measure lookupMeasureOrNull(String name, AiSchema schema) {
        if (name == null || name.isEmpty()) return null;
        String k = AiSchema.key(name);
        AiSchema.Measure m = schema.measures.get(k);
        if (m == null) {
            String aliasTarget = schema.measureAliases.get(k);
            if (aliasTarget != null) m = schema.measures.get(aliasTarget);
        }
        return m;
    }

    private static AiPiiException piiRefusal(String field, String what) {
        return new AiPiiException(
                field,
                what + " is annotated PII (saiku.semantic.pii=true) and cannot be queried over the AI "
                        + "surface. PII columns are refused on measures, rows, columns, filters, order and "
                        + "named-set expressions alike — query an aggregate measure or a non-PII level over "
                        + "the same dimension instead.",
                null);
    }

    /**
     * saiku#818: pre-flight check that every level the request touches has its declared
     * {@code requiredFilters} satisfied by an entry in {@code req.getFilters()} with
     * matching hierarchy/level and a non-empty {@code members[]} list. Throws
     * {@link AiValidationException} ({@code field="filters"}) with the cube-wide
     * required-filter set as {@code available[]} so the agent can fix the query in
     * one retry without a {@code /ai/schema} round-trip.
     */
    private static void validateRequiredFilters(AiQueryRequest req, AiSchema schema) {
        java.util.List<AiSchema.RequiredFilter> touched = new java.util.ArrayList<>();
        java.util.List<AiAxisSelection> all = new java.util.ArrayList<>();
        if (req.getRows() != null) all.addAll(req.getRows());
        if (req.getColumns() != null) all.addAll(req.getColumns());
        for (AiAxisSelection axis : all) {
            AiSchema.Level lvl = resolveLevel(axis.getDimension(), axis.getHierarchy(), axis.getLevel(), schema);
            if (lvl != null && lvl.requiredFilters != null) {
                touched.addAll(lvl.requiredFilters);
            }
        }
        if (req.getFilters() != null) {
            for (AiFilterSelection f : req.getFilters()) {
                AiSchema.Level lvl = resolveLevel(f.getDimension(), f.getHierarchy(), f.getLevel(), schema);
                if (lvl != null && lvl.requiredFilters != null) {
                    touched.addAll(lvl.requiredFilters);
                }
            }
        }
        if (touched.isEmpty()) return;
        for (AiSchema.RequiredFilter rf : touched) {
            if (!isFilterSatisfied(req, rf)) {
                throw new AiValidationException(
                        "filters",
                        "Level requires a filter on " + rf.hierarchy + "/" + rf.level + " with non-empty members.",
                        allCubeRequiredFilters(schema));
            }
        }
    }

    private static AiSchema.Level resolveLevel(String dimName, String hierName, String levelName, AiSchema schema) {
        if (dimName == null || levelName == null) return null;
        String dimK = AiSchema.key(dimName);
        AiSchema.Dimension d = schema.dimensions.get(dimK);
        if (d == null) {
            String alias = schema.dimensionAliases.get(dimK);
            if (alias != null) d = schema.dimensions.get(alias);
        }
        if (d == null) return null;
        AiSchema.Hierarchy h;
        if (hierName == null || hierName.isEmpty()) {
            if (d.hierarchies.size() != 1) return null;
            h = d.hierarchies.values().iterator().next();
        } else {
            String hierK = AiSchema.key(hierName);
            h = d.hierarchies.get(hierK);
            if (h == null) {
                String alias = d.hierarchyAliases.get(hierK);
                if (alias != null) h = d.hierarchies.get(alias);
            }
        }
        if (h == null) return null;
        String lvlK = AiSchema.key(levelName);
        AiSchema.Level l = h.levels.get(lvlK);
        if (l == null) {
            String alias = h.levelAliases.get(lvlK);
            if (alias != null) l = h.levels.get(alias);
        }
        return l;
    }

    private static boolean isFilterSatisfied(AiQueryRequest req, AiSchema.RequiredFilter rf) {
        if (req.getFilters() == null) return false;
        String rfHierKey = AiSchema.key(rf.hierarchy);
        String rfLevelKey = AiSchema.key(rf.level);
        for (AiFilterSelection f : req.getFilters()) {
            String fHier = f.getHierarchy();
            String fLevel = f.getLevel();
            if (fHier == null || fLevel == null) continue;
            if (!AiSchema.key(fHier).equals(rfHierKey)) continue;
            if (!AiSchema.key(fLevel).equals(rfLevelKey)) continue;
            if (f.getMembers() == null || f.getMembers().isEmpty()) continue;
            return true;
        }
        return false;
    }

    private static java.util.List<String> allCubeRequiredFilters(AiSchema schema) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (AiSchema.Dimension d : schema.dimensions.values()) {
            for (AiSchema.Hierarchy h : d.hierarchies.values()) {
                for (AiSchema.Level l : h.levels.values()) {
                    if (l.requiredFilters == null) continue;
                    for (AiSchema.RequiredFilter rf : l.requiredFilters) {
                        out.add(rf.hierarchy + "/" + rf.level);
                    }
                }
            }
        }
        return new java.util.ArrayList<>(out);
    }
}
