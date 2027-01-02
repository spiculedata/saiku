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
package org.saiku.service.olap;

import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringWriter;
import java.io.Writer;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import mondrian.olap4j.SaikuMondrianHelper;
import org.apache.commons.lang3.StringUtils;
import org.olap4j.Axis;
import org.olap4j.CellSet;
import org.olap4j.CellSetAxis;
import org.olap4j.OlapConnection;
import org.olap4j.OlapException;
import org.olap4j.OlapStatement;
import org.olap4j.Position;
import org.olap4j.mdx.ParseTreeNode;
import org.olap4j.mdx.ParseTreeWriter;
import org.olap4j.mdx.SelectNode;
import org.olap4j.mdx.parser.impl.DefaultMdxParserImpl;
import org.olap4j.metadata.Cube;
import org.olap4j.metadata.Dimension;
import org.olap4j.metadata.Hierarchy;
import org.olap4j.metadata.Level;
import org.olap4j.metadata.Measure;
import org.olap4j.metadata.Member;
import org.saiku.olap.dto.SaikuCube;
import org.saiku.olap.dto.SaikuHierarchy;
import org.saiku.olap.dto.SaikuLevel;
import org.saiku.olap.dto.SaikuMember;
import org.saiku.olap.dto.SimpleCubeElement;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.query.IQuery;
import org.saiku.olap.query.IQuery.QueryType;
import org.saiku.olap.query.OlapQuery;
import org.saiku.olap.query.QueryDeserializer;
import org.saiku.olap.query2.*;
import org.saiku.olap.query2.ThinQueryModel.AxisLocation;
import org.saiku.olap.query2.util.Fat;
import org.saiku.olap.query2.util.Thin;
import org.saiku.olap.result.ArrowCellsetWriter;
import org.saiku.olap.util.ObjectUtil;
import org.saiku.olap.util.OlapResultSetUtil;
import org.saiku.olap.util.QueryConverter;
import org.saiku.olap.util.QueryGuardrails;
import org.saiku.olap.util.SaikuProperties;
import org.saiku.olap.util.SaikuUniqueNameComparator;
import org.saiku.olap.util.formatter.CellSetFormatterFactory;
import org.saiku.olap.util.formatter.FlattenedCellSetFormatter;
import org.saiku.olap.util.formatter.ICellSetFormatter;
import org.saiku.query.Query;
import org.saiku.query.QueryDetails;
import org.saiku.query.QueryHierarchy;
import org.saiku.query.QueryLevel;
import org.saiku.query.util.QueryUtil;
import org.saiku.service.cache.QueryCacheKey;
import org.saiku.service.cache.SaikuQueryCache;
import org.saiku.service.cache.SaikuQueryCache.CachedQueryResult;
import org.saiku.service.olap.drillthrough.DimensionResultInfo;
import org.saiku.service.olap.drillthrough.DrillThroughResult;
import org.saiku.service.olap.drillthrough.DrillthroughUtils;
import org.saiku.service.olap.drillthrough.MeasureResultInfo;
import org.saiku.service.olap.drillthrough.ResultInfo;
import org.saiku.service.olap.totals.AxisInfo;
import org.saiku.service.olap.totals.TotalNode;
import org.saiku.service.olap.totals.TotalsListsBuilder;
import org.saiku.service.olap.totals.aggregators.TotalAggregator;
import org.saiku.service.user.UserService;
import org.saiku.service.util.KeyValue;
import org.saiku.service.util.QueryContext;
import org.saiku.service.util.QueryContext.ObjectKey;
import org.saiku.service.util.QueryContext.Type;
import org.saiku.service.util.exception.SaikuAccessDeniedException;
import org.saiku.service.util.exception.SaikuServiceException;
import org.saiku.service.util.export.CsvExporter;
import org.saiku.service.util.export.ExcelExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class ThinQueryService implements Serializable {

    /**
     * Unique serialization UID
     */
    private static final long serialVersionUID = -7615296596528274904L;

    private static final Logger log = LoggerFactory.getLogger(ThinQueryService.class);

    private static final AtomicLong ID_GENERATOR = new AtomicLong();

    private OlapDiscoverService olapDiscoverService;

    /**
     * Optional Ossie-flavoured executor. Only invoked for {@code ThinQuery} instances with
     * {@code queryType=OSSIE}; null in non-Ossie deployments (existing MDX-only setups continue
     * to work unchanged).
     */
    private org.saiku.service.ossie.OssieQueryService ossieQueryService;

    public void setOssieQueryService(org.saiku.service.ossie.OssieQueryService s) {
        this.ossieQueryService = s;
    }

    /**
     * Exposed for {@code Query2Resource}'s "Show SQL" endpoint. Delegates to
     * {@link org.saiku.service.ossie.OssieQueryService#previewSql} so the workbench can render
     * the SQL its shelf state produces without dispatching an execution.
     */
    public org.saiku.service.ossie.OssieQueryService getOssieQueryService() {
        return ossieQueryService;
    }

    private CellSetFormatterFactory cff = new CellSetFormatterFactory();

    private final Map<String, QueryContext> context = new HashMap<>();

    /** Optional disk-backed Arrow cache. Null (or disabled) ⇒ always execute live. */
    private SaikuQueryCache queryCache;

    /** Optional in-flight query coalescer (saiku#946). Null/disabled ⇒ every
     *  call executes independently. Dedupes concurrent identical executions. */
    private QueryCoalescer queryCoalescer;

    /**
     * Optional — current user's Saiku role-set, mixed into the cache key so role-masked
     * cellsets never leak across roles (saiku#1114). Null in non-Spring/standalone contexts.
     */
    private UserService userService;

    /**
     * Optional — per-caller identity seam (saiku#2538), mixed into the cache key when the
     * datasource's result visibility varies by warehouse account (security.type=passthrough),
     * so two users with the SAME Saiku roles never share a cached cellset or coalesce onto
     * each other's execution. Null in non-Spring/standalone contexts ⇒ legacy role-only key.
     */
    private QueryCacheIdentityContext identityContext;

    public void setUserService(UserService userService) {
        this.userService = userService;
    }

    /** saiku#2538 — per-caller identity seam for the result caches; see {@link #cacheKeyFor}. */
    public void setIdentityContext(QueryCacheIdentityContext identityContext) {
        this.identityContext = identityContext;
    }

    public void setOlapDiscoverService(OlapDiscoverService os) {
        this.olapDiscoverService = os;
    }

    public void setCellSetFormatterFactory(CellSetFormatterFactory cff) {
        this.cff = cff;
    }

    public void setQueryCache(SaikuQueryCache queryCache) {
        this.queryCache = queryCache;
    }

    public SaikuQueryCache getQueryCache() {
        return queryCache;
    }

    public void setQueryCoalescer(QueryCoalescer queryCoalescer) {
        this.queryCoalescer = queryCoalescer;
    }

    public QueryCoalescer getQueryCoalescer() {
        return queryCoalescer;
    }

    /**
     * Execute {@code tq}, returning raw Arrow IPC bytes. On cache hit the
     * bytes are read from disk and the query is NOT re-executed (Mondrian is
     * untouched). On miss, the query runs, the {@link CellSet} is written via
     * {@link ArrowCellsetWriter}, the bytes are cached, and returned.
     *
     * <p>Failed queries are never cached. Drillthrough is out of scope — see
     * Phase 5 Task 8 for its own cache story.
     */
    public CachedQueryResult executeCached(ThinQuery tq) {
        // Always register the per-session QueryContext for this name BEFORE
        // consulting the cache. A cache hit returns the stored arrow bytes
        // without going through executeInternalQuery, leaving
        // context.get(name) == null — and downstream consumers like
        // drillthrough() then NPE on context.get(queryName).getOlapQuery().
        // For QUERYMODEL queries we also need to populate the MDX (which
        // is what updateQuery does inside executeInternalQuery) so that
        // post-execute consumers can read tq.getMdx().
        if (ThinQuery.Type.QUERYMODEL.equals(tq.getType()) && StringUtils.isBlank(tq.getMdx())) {
            try {
                updateQuery(tq);
            } catch (Exception e) {
                throw new SaikuServiceException("Failed to materialise MDX for cached query: " + tq.getName(), e);
            }
        }
        createQuery(tq);

        final String cubeVersion = QueryCacheKey.cubeVersion(tq);
        // Mix the caller's role-set into the key so a role-masked cellset is never served
        // to a different role from cache (saiku#1114), and the caller's identity so two
        // users of a pass-through datasource never share a cellset (saiku#2538).
        final String key = cacheKeyFor(tq, cubeVersion);

        // key == null (saiku#2538): the caller's role-set or per-user identity could not be
        // resolved — FAIL CLOSED and execute live rather than consulting the shared cache
        // with a degraded key.
        if (queryCache == null || !queryCache.isEnabled() || key == null) {
            CachedQueryResult r = runAndMaterialise(tq);
            log.info(
                    "saiku.query.executed format=arrow cacheHit=false bytes={} runtimeMs={} rows={} queryName={}",
                    r.arrowBytes == null ? 0 : r.arrowBytes.length,
                    r.runtimeMs,
                    r.rows,
                    tq.getName());
            return r;
        }

        CachedQueryResult result = queryCache.get(key, cubeVersion, () -> runAndMaterialise(tq));
        log.info(
                "saiku.query.executed format=arrow cacheHit={} bytes={} runtimeMs={} rows={} queryName={}",
                result.cacheHit,
                result.arrowBytes == null ? 0 : result.arrowBytes.length,
                result.runtimeMs,
                result.rows,
                tq.getName());
        return result;
    }

    /**
     * Package-private seam (saiku#1114) so the role-aware cache key is unit-testable without a
     * live olap connection: builds the cellset cache key for {@code tq} exactly as {@link
     * #executeCached} does, mixing in the current user's Mondrian role-set via {@link
     * #currentRolesForCacheKey()}, and — when the datasource's result visibility varies by
     * warehouse account — the caller's identity via {@link #callerIdentityForCache} (saiku#2538).
     * The original #1114 leak was the call-site omitting the role-set — this IS that call-site,
     * so the wiring (not just {@link QueryCacheKey#of}) is pinned by {@code
     * ThinQueryServiceCacheKeyTest}.
     *
     * <p>FAIL CLOSED (saiku#2538): returns {@code null} when the key cannot be built — an
     * exception reading the caller's roles, a throwing identity seam, or a key-build failure —
     * so {@link #executeCached} bypasses the cache and {@link #coalesceKey} disables
     * coalescing rather than degrading to a key another caller could share.
     */
    String cacheKeyFor(ThinQuery tq, String cubeVersion) {
        try {
            return QueryCacheKey.of(tq, cubeVersion, currentRolesForCacheKey(), callerIdentityForCache(tq));
        } catch (Exception e) {
            log.warn(
                    "saiku#2538: cache key unresolvable for query {} — bypassing the caches (fail-closed)",
                    tq.getName(),
                    e);
            return null;
        }
    }

    /**
     * The per-caller identity fragment for the result caches (saiku#2538), or the empty string
     * when identity does not distinguish results on this datasource. Null seam (standalone) ⇒
     * empty ⇒ legacy role-only key. A THROWING seam propagates — {@link #cacheKeyFor} turns
     * that into a null key, i.e. the caches are bypassed, never shared.
     */
    private String callerIdentityForCache(ThinQuery tq) {
        if (identityContext == null) {
            return "";
        }
        String connection = tq.getCube() == null ? null : tq.getCube().getConnection();
        String identity = identityContext.identityKey(connection);
        return identity == null ? "" : identity;
    }

    /**
     * Coalescing key (saiku#946) — the SAME role-aware identity the result cache
     * uses (cube + MDX/model + slicer + role-set), so concurrent identical
     * executions dedupe and a role-masked result is never shared across roles
     * (the #1114 hazard). Formatter is intentionally NOT in the key: coalescing
     * is on the formatter-independent CellSet (Mondrian execution); each caller
     * formats that shared CellSet afterwards, one at a time. Returns null (⇒ no coalescing) if a key
     * can't be built, so a keying failure never breaks the query.
     */
    private String coalesceKey(ThinQuery tq) {
        try {
            // saiku#2538: the key is the SAME per-user identity the result cache uses, so two
            // users of a pass-through datasource never coalesce onto each other's execution
            // (and never register the other user's CellSet in their own context). A null key
            // (unresolvable roles/identity — fail closed) disables coalescing for the call.
            return cacheKeyFor(tq, QueryCacheKey.cubeVersion(tq));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The current user's Saiku role-set for cache-key isolation, or empty when it can't be
     * resolved because there IS no context (no Spring/session context — boot, scheduled tasks,
     * standalone). saiku#2538: a THROWING resolution (security context present but unreadable)
     * is no longer swallowed into the role-less key here — it propagates to {@link
     * #cacheKeyFor}, which fails closed and bypasses the caches, because a degraded shared key
     * can hand one caller another caller's cellset.
     */
    private java.util.Collection<String> currentRolesForCacheKey() {
        if (userService == null) {
            return java.util.Collections.emptyList();
        }
        String[] roles = userService.getCurrentUserRoles();
        return roles == null ? java.util.Collections.emptyList() : java.util.Arrays.asList(roles);
    }

    /** Live-execute the query and encode the CellSet to Arrow IPC bytes. */
    private CachedQueryResult runAndMaterialise(ThinQuery tq) {
        long start = System.currentTimeMillis();
        CellSet cellSet;
        try {
            cellSet = executeInternalQuery(tq);
        } catch (Exception e) {
            throw new SaikuServiceException("Can't execute query: " + tq.getName(), e);
        }
        // Fetch the post-update query (executeInternalQuery stores it).
        ThinQuery tqAfter =
                context.containsKey(tq.getName()) ? context.get(tq.getName()).getOlapQuery() : tq;
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        try {
            // Reads cells, and the query's context already holds this result: see
            // OlapResultSetUtil.cellSet2Matrix.
            synchronized (cellSet) {
                new ArrowCellsetWriter().write(cellSet, tqAfter, baos);
            }
        } catch (java.io.IOException e) {
            throw new SaikuServiceException("Failed to serialise CellSet to Arrow for " + tq.getName(), e);
        }
        long runtime = System.currentTimeMillis() - start;
        int rows = 0;
        if (cellSet != null && !cellSet.getAxes().isEmpty()) {
            rows = cellSet.getAxes().get(0).getPositionCount();
        }
        return new CachedQueryResult(baos.toByteArray(), runtime, rows, false);
    }

    public ThinQuery createQuery(ThinQuery tq) {
        if (StringUtils.isBlank(tq.getName())) {
            tq.setName(UUID.randomUUID().toString());
        }
        Map<String, Object> cubeProperties = olapDiscoverService.getProperties(tq.getCube());
        tq.getProperties().putAll(cubeProperties);
        QueryContext qt = context.get(tq.getName());
        if (qt == null) {
            qt = new QueryContext(Type.OLAP, tq);
            this.context.put(tq.getName(), qt);
        }
        // saiku#1131: always refresh the QUERY pointer with the inbound
        // ThinQuery. The pre-fix code only stored on first-create, leaving
        // a stale ThinQuery in ObjectKey.QUERY when a subsequent call
        // reused the same queryName but changed type / mdx / queryModel
        // (e.g. workspace flipping from QUERYMODEL to MDX after the user
        // clicked Edit-in-canvas in the AI Query drawer). Downstream
        // readers like ArrowCellsetWriter pull mdx from
        // queryContext.getOlapQuery(), so the stale entry would surface
        // the prior mdx + 0 rows even though the wire request was valid.
        qt.store(ObjectKey.QUERY, tq);
        return tq;
    }

    public QueryContext getContext(String name) {
        return this.context.get(name);
    }

    /**
     * saiku#862: import an externally-built ThinQuery + CellSet into this
     * session's context. Lets the AI Query API's async-drillthrough path
     * re-attach a previously-executed async query to the current request
     * session so {@link #drillthrough(String, java.util.List, Integer, String)}
     * can resolve the QueryContext by name.
     *
     * <p>Without this hook, a drillthrough request that lands on a different
     * session than the one that submitted the async query hits an empty
     * context map and the resource layer surfaces a "Unknown queryId" 404
     * even though the underlying AsyncQueryHandle still has the cellset
     * loaded.
     */
    public void registerExternalContext(ThinQuery query, CellSet cellSet) {
        if (query == null || query.getName() == null) return;
        QueryContext qc = context.get(query.getName());
        if (qc == null) {
            qc = new QueryContext(Type.OLAP, query);
            context.put(query.getName(), qc);
        }
        qc.store(ObjectKey.QUERY, query);
        if (cellSet != null) {
            qc.store(ObjectKey.RESULT, cellSet);
        }
    }

    @Deprecated
    public ThinQuery createEmpty(String name, SaikuCube cube) {
        try {
            Cube cub = olapDiscoverService.getNativeCube(cube);
            Query query = new Query(name, cub);
            return Thin.convert(query, cube);

        } catch (Exception e) {
            log.error("Cannot create new query for cube :" + cube, e);
        }
        return null;
    }

    CellSet executeInternalQuery(ThinQuery query) throws Exception {
        String runId = "RUN#:" + ID_GENERATOR.getAndIncrement();
        QueryContext queryContext = context.get(query.getName());

        if (queryContext == null) {
            queryContext = new QueryContext(Type.OLAP, query);
            this.context.put(query.getName(), queryContext);
        }

        OlapConnection con =
                olapDiscoverService.getNativeConnection(query.getCube().getConnection());
        if (StringUtils.isNotBlank(query.getCube().getCatalog())) {
            con.setCatalog(query.getCube().getCatalog());
        }

        if (queryContext.contains(ObjectKey.STATEMENT)) {
            Statement s = queryContext.getStatement();
            s.cancel();
            s.close();
            s = null;
            queryContext.remove(ObjectKey.STATEMENT);
        }

        OlapStatement stmt = con.createStatement();
        // saiku#1914: bound the main execute path — Mondrian ran with
        // mondrian.rolap.queryTimeout=0, so a CROSSJOIN over high-cardinality
        // hierarchies ran unbounded until it exhausted the query pool / heap.
        QueryGuardrails.applyQueryTimeout(stmt);
        queryContext.store(ObjectKey.STATEMENT, stmt);

        query = updateQuery(query);

        try {
            String mdx = query.getParameterResolvedMdx();
            log.info(runId + "\tType:" + query.getType() + ":\n" + mdx);

            CellSet cs = stmt.executeOlapQuery(mdx);
            queryContext.store(ObjectKey.RESULT, cs);
            if (query != null) {
                queryContext.store(ObjectKey.QUERY, query);
            }
            return cs;
        } finally {
            stmt.close();
            queryContext.remove(ObjectKey.STATEMENT);
        }
    }

    public CellDataSet execute(ThinQuery tq) {
        // OSSIE queries take a completely separate execution path — no MDX, no olap4j, no
        // formatter. Dispatch before the Mondrian-flavoured branch so we never touch
        // olapDiscoverService.getNativeConnection (which would blow up on an OSSIE connection).
        if ("OSSIE".equalsIgnoreCase(tq.getQueryType())) {
            if (ossieQueryService == null) {
                throw new SaikuServiceException(
                        "OSSIE query submitted but OssieQueryService is not wired — check spring config");
            }
            try {
                return ossieQueryService.execute(tq);
            } catch (SaikuAccessDeniedException e) {
                // saiku#1393 — let the typed access-denial propagate unwrapped so REST/MCP callers
                // can map it to 403 instead of a generic 500.
                throw e;
            } catch (Exception e) {
                throw new SaikuServiceException("Failed to execute OSSIE query: " + tq.getName(), e);
            }
        }
        if (tq.getProperties().containsKey("saiku.olap.result.formatter")) {
            return execute(
                    tq, tq.getProperties().get("saiku.olap.result.formatter").toString());
        }
        return execute(tq, "");
    }

    public CellDataSet execute(ThinQuery tq, String formatter) {
        String formatterName = formatter == null ? "" : formatter.toLowerCase();
        ICellSetFormatter cf = cff.forName(formatterName);
        return execute(tq, cf);
    }

    public CellDataSet getFormattedResult(String query, String format) throws Exception {
        QueryContext qc = getContext(query);
        ThinQuery tq = qc.getOlapQuery();
        CellSet cs = qc.getOlapResult();
        String formatterName = (StringUtils.isBlank(format) ? "" : format.toLowerCase());
        ICellSetFormatter cf = cff.forName(formatterName);
        CellDataSet result = OlapResultSetUtil.cellSet2Matrix(cs, cf);

        if (ThinQuery.Type.QUERYMODEL.equals(tq.getType())
                && cf instanceof FlattenedCellSetFormatter
                && tq.hasAggregators()) {
            calculateTotals(tq, result, cs, cf);
        }
        return result;
    }

    private CellDataSet execute(ThinQuery tq, ICellSetFormatter formatter) {
        try {

            Long start = (new Date()).getTime();
            log.debug("Query Start");
            // saiku#946: dedupe concurrent identical executions. The first caller
            // for a (cube,MDX,slicer,role) key runs the Mondrian query; concurrent
            // callers share its CellSet for a short window. A coalesced caller
            // skipped executeInternalQuery (which registers per-name context), so we
            // re-register the shared result onto THIS caller's context — otherwise
            // drillthrough/cancel on a coalesced tile would NPE on a null context.
            CellSet cellSet;
            final String coalesceKey = (queryCoalescer != null && queryCoalescer.isEnabled()) ? coalesceKey(tq) : null;
            if (coalesceKey != null) {
                cellSet = queryCoalescer.coalesce(coalesceKey, () -> {
                    try {
                        return executeInternalQuery(tq);
                    } catch (Exception e) {
                        throw new SaikuServiceException("Can't execute query: " + tq.getName(), e);
                    }
                });
                registerExternalContext(tq, cellSet);
            } else {
                cellSet = executeInternalQuery(tq);
            }
            log.debug("Query End");
            String runId = "RUN#:" + ID_GENERATOR.get();
            Long exec = (new Date()).getTime();

            CellDataSet result = OlapResultSetUtil.cellSet2Matrix(cellSet, formatter);
            Long format = (new Date()).getTime();

            if (ThinQuery.Type.QUERYMODEL.equals(tq.getType())
                    && formatter instanceof FlattenedCellSetFormatter
                    && tq.hasAggregators()) {
                calculateTotals(tq, result, cellSet, formatter);
            }
            Long totals = (new Date()).getTime();
            log.info(runId + "\tSize: " + result.getWidth() + "/" + result.getHeight() + "\tExecute:\t" + (exec - start)
                    + "ms\tFormat:\t" + (format - exec) + "ms\tTotals:\t" + (totals - format) + "ms\t Total: "
                    + (totals - start) + "ms");

            result.setRuntime((int) (format - start)); // saiku#1036: new Double(...) is deprecated-for-removal
            log.info(
                    "saiku.query.executed format=json cacheHit=false bytes=-1 runtimeMs={} rows={} queryName={}",
                    (totals - start),
                    result.getHeight(),
                    tq.getName());
            return result;
        } catch (Exception | Error e) {
            throw new SaikuServiceException("Can't execute query: " + tq.getName(), e);
        }
    }

    public void cancel(String name) throws SQLException {
        if (context.containsKey(name)) {
            QueryContext queryContext = context.get(name);
            if (queryContext.contains(ObjectKey.STATEMENT)) {
                Statement stmt = queryContext.getStatement();
                if (stmt != null && !stmt.isClosed()) {
                    stmt.cancel();
                    stmt.close();
                }
                stmt = null;
                queryContext.remove(ObjectKey.STATEMENT);
            }
        }
    }

    private void getEnabledCMembers(ThinQueryModel qm, ThinQueryModel queryModel) {
        int i = 0;
        for (Map.Entry<AxisLocation, ThinAxis> entry : qm.getAxes().entrySet()) {
            ThinAxis v = entry.getValue();
            for (ThinHierarchy h : v.getHierarchies()) {
                for (Map.Entry<String, ThinLevel> entry1 : h.getLevels().entrySet()) {
                    ThinLevel v2 = entry1.getValue();
                    if (v2.getSelection() != null) {
                        for (ThinMember m : v2.getSelection().getMembers()) {

                            if (m.getType() != null && m.getType().equals("calculatedmember")) {
                                Map<AxisLocation, ThinAxis> ax = queryModel.getAxes();
                                ThinAxis sax = ax.get(entry.getKey());
                                List<ThinHierarchy> h2 = sax.getHierarchies();
                                Map<String, ThinLevel> l = h2.get(i).getLevels();
                                ThinLevel l2 = l.get(entry1.getKey());
                                l2.getSelection().getMembers().add(m);

                                queryModel
                                        .getAxes()
                                        .get(entry.getKey())
                                        .getHierarchies()
                                        .get(i)
                                        .getLevels()
                                        .get(entry1.getKey())
                                        .getSelection()
                                        .getMembers()
                                        .add(m);
                            }
                        }
                    }
                }
                i++;
            }
        }
    }

    public ThinQuery updateQuery(ThinQuery old) throws Exception {
        if (ThinQuery.Type.QUERYMODEL.equals(old.getType())) {
            Cube cub = olapDiscoverService.getNativeCube(old.getCube());
            Query q = Fat.convert(old, cub);
            List<ThinCalculatedMember> cms = old.getQueryModel().getCalculatedMembers();
            ThinQuery tqAfter = Thin.convert(q, old.getCube());
            tqAfter.getQueryModel().setCalculatedMembers(cms);
            getEnabledCMembers(old.getQueryModel(), tqAfter.getQueryModel());

            // Set measures aggregators
            for (ThinMeasure measure : tqAfter.getQueryModel().getDetails().getMeasures()) {
                for (ThinMeasure oldMeasure : old.getQueryModel().getDetails().getMeasures()) {
                    if (measure.getUniqueName().equals(oldMeasure.getUniqueName())) {
                        measure.getAggregators().addAll(oldMeasure.getAggregators());
                        break;
                    }
                }
            }

            old.setQueryModel(tqAfter.getQueryModel());
            old.setMdx(tqAfter.getMdx());
        }
        if (context.containsKey(old.getName())) {
            QueryContext qc = context.get(old.getName());
            qc.store(ObjectKey.QUERY, old);
        }
        String mdx = old.getMdx();
        List<String> params = QueryUtil.parseParameters(mdx);
        old.addParameters(params);

        Map<String, Object> cubeProperties = olapDiscoverService.getProperties(old.getCube());
        old.getProperties().putAll(cubeProperties);

        /**
         * TODO NASTY HACK REMOVE IN NEXT RELEASE
         */
        old = removeDupSelections(old);
        return old;
    }

    // Package-private + static (uses only its argument, no instance state) so the
    // null-selection guard below is unit-testable without standing up the bean
    // (saiku#1362 — the AI edit-in-canvas NPE regression).
    static ThinQuery removeDupSelections(ThinQuery old) {
        // Pure-MDX queries (e.g. those built by AiSchemaConverter) carry no
        // queryModel — there are no model-side selections to deduplicate.
        if (old == null || old.getQueryModel() == null) return old;
        Map<AxisLocation, ThinAxis> map = old.getQueryModel().getAxes();
        for (Map.Entry<AxisLocation, ThinAxis> entry : map.entrySet()) {
            for (ThinHierarchy h : entry.getValue().getHierarchies()) {
                Map<String, ThinLevel> map2 = h.getLevels();
                for (Map.Entry<String, ThinLevel> levelentry : map2.entrySet()) {
                    // Levels without a selection (the AI-built queryModel path
                    // produces these — e.g. an axis-only Date.(All) with no
                    // member filter) have nothing to deduplicate. Skipping
                    // them avoids the NPE that surfaced when the AI Ask
                    // 'edit in canvas' re-executed an AI-built model client-
                    // side: the dedupe pass assumed every level carried a
                    // non-null selection, which holds for chip-built queries
                    // (every level gets a selection from the picker) but not
                    // for AI-built ones (the converter only sets selection
                    // when the AiQueryRequest names members).
                    ThinSelection selection = levelentry.getValue().getSelection();
                    if (selection == null) continue;
                    List<ThinMember> members = selection.getMembers();

                    List<ThinMember> uniqueMembers = new ArrayList<>();
                    Map<String, ThinMember> temp = new HashMap<>();
                    for (ThinMember tm : members) {
                        temp.put(tm.getUniqueName(), tm);
                    }

                    for (ThinMember tm : members) {
                        if (temp.containsKey(tm.getUniqueName())) {
                            uniqueMembers.add(tm);
                            temp.remove(tm.getUniqueName());
                        }
                    }

                    levelentry.getValue().getSelection().setMembers(uniqueMembers);
                }
            }
        }
        return old;
    }

    public void deleteQuery(String queryName) {
        try {
            if (context.containsKey(queryName)) {
                QueryContext qc = context.remove(queryName);
                qc.destroy();
            }
        } catch (Exception e) {
            throw new SaikuServiceException(e);
        }
    }

    /**
     * List the named sets currently defined on a query's model (saiku#824).
     * @param queryName The query name
     * @return the live {@link ThinNamedSet} list backing {@code tq.getQueryModel().getNamedSets()}
     */
    public List<ThinNamedSet> getNamedSets(String queryName) {
        return requireQueryModel(queryName).getNamedSets();
    }

    /**
     * Append a named set to a query's model (saiku#824). Validates the same
     * shape {@code AiSchemaConverter#validateNamedSets} enforces for the AI Query
     * API's inline {@code namedSets[]}: non-blank {@code name}/{@code expression},
     * unique {@code name} among the entries already on the model.
     * @param queryName The query name
     * @param namedSet The named set to append
     * @return the appended named set
     */
    public ThinNamedSet addNamedSet(String queryName, ThinNamedSet namedSet) {
        ThinQueryModel qm = requireQueryModel(queryName);
        if (namedSet == null) {
            throw new IllegalArgumentException("Named set body must not be null");
        }
        String name = namedSet.getName();
        if (StringUtils.isBlank(name)) {
            throw new IllegalArgumentException("Named set requires a non-blank 'name'");
        }
        if (StringUtils.isBlank(namedSet.getExpression())) {
            throw new IllegalArgumentException("Named set '" + name + "' requires a non-blank 'expression'");
        }
        for (ThinNamedSet existing : qm.getNamedSets()) {
            if (name.equals(existing.getName())) {
                throw new IllegalArgumentException(
                        "Duplicate named-set name '" + name + "'. Each named set on a query must use a unique name.");
            }
        }
        qm.getNamedSets().add(namedSet);
        return namedSet;
    }

    /**
     * Remove a named set from a query's model by name (saiku#824).
     * @param queryName The query name
     * @param setName The named set's name
     */
    public void removeNamedSet(String queryName, String setName) {
        ThinQueryModel qm = requireQueryModel(queryName);
        boolean removed = qm.getNamedSets().removeIf(ns -> setName.equals(ns.getName()));
        if (!removed) {
            throw new SaikuServiceException("No named set '" + setName + "' on query: " + queryName);
        }
    }

    /**
     * Resolve {@code queryName}'s {@link ThinQueryModel}, lazily attaching an empty
     * one if the stored {@link ThinQuery} doesn't carry one yet (the MDX
     * constructor path leaves {@code queryModel} null — see {@link ThinQuery}).
     */
    private ThinQueryModel requireQueryModel(String queryName) {
        if (!context.containsKey(queryName)) {
            throw new SaikuServiceException("Cannot get query from context: " + queryName);
        }
        ThinQuery tq = context.get(queryName).getOlapQuery();
        ThinQueryModel qm = tq.getQueryModel();
        if (qm == null) {
            qm = new ThinQueryModel();
            tq.setQueryModel(qm);
        }
        return qm;
    }

    public byte[] getExport(String queryName, String type) {
        return getExport(queryName, type, new FlattenedCellSetFormatter());
    }

    /**
     * This method is called by the Query2Resource class (REST resource) of
     * saiku-web project. It responds to requests to URLs with the following
     * format: /saiku/api/query/{queryname}/export/{xls|csv|pdf|html}/{flat|flattened|hierarchical}
     * This is the starting point of the whole export process.
     *
     * @param queryName Each query is assigned an unique identifier, those
     *                  queries are stored in a session hashmap with this query
     *                  name as its key.
     * @param type The file type of the exported query. Right now, there are
     *             four applicable file formats: xls, csv, pdf and html.
     * @param formatter The name of the cell formatter used to produce the
     *                  final representation of the exported query. Currently,
     *                  there are three cell formatters types available: flat,
     *                  flattened and hierarchical.
     * @return A byte array of the exported query in the selected file format,
     * using the appropriate cell formatter.
     */
    public byte[] getExport(String queryName, String type, String formatter) {
        String formatterName = formatter == null ? "" : formatter.toLowerCase();
        ICellSetFormatter cf = cff.forName(formatterName);
        return getExport(queryName, type, cf);
    }

    /**
     * This method is called internally, with a cell formatter instance instead
     * of its name. Here, the input is sanitized, the query is retrieved via its
     * name, the query is executed again, its results is than used to build a
     * cell dataset (using the respective cell formatter), the totals and
     * subtotals are than calculated and placed in this cell dataset, finally,
     * the result is exported to the desired format (this is done by the
     * ExcelExporter or CsvExporter classes).
     */
    private byte[] getExport(String queryName, String type, ICellSetFormatter formatter) {
        if (StringUtils.isNotBlank(type) && context.containsKey(queryName)) {
            // Query Context
            QueryContext qc = context.get(queryName);

            // Query
            ThinQuery tq = qc.getOlapQuery();

            // Query exec result
            CellSet rs = qc.getOlapResult();

            // Query result as table
            CellDataSet table = OlapResultSetUtil.cellSet2Matrix(rs, formatter);

            // Calculate totals and sub totals
            if (ThinQuery.Type.QUERYMODEL.equals(tq.getType())
                    && formatter instanceof FlattenedCellSetFormatter
                    && tq.hasAggregators()) {
                try {
                    calculateTotals(tq, table, rs, formatter);
                } catch (Exception e) {
                    // Ignore totals calculation errors
                    log.error(e.getMessage(), e);
                }
            }

            List<ThinHierarchy> filterHierarchies = null;

            if (ThinQuery.Type.QUERYMODEL.equals(tq.getType())) {
                filterHierarchies =
                        tq.getQueryModel().getAxes().get(AxisLocation.FILTER).getHierarchies();
            }

            if (type.equalsIgnoreCase("xls")) {
                return ExcelExporter.exportExcel(table, formatter, filterHierarchies);
            } else if (type.equalsIgnoreCase("csv")) {
                return CsvExporter.exportCsv(
                        rs, SaikuProperties.webExportCsvDelimiter, SaikuProperties.webExportCsvTextEscape, formatter);
            }
        }
        return new byte[0];
    }

    public ResultSet drillthrough(String queryName, int maxrows, String returns) {
        return drillthrough(queryName, maxrows, null, returns);
    }

    /**
     * Drillthrough with optional {@code FIRST_ROWSET} bound (saiku#774).
     *
     * <p>MDX precedence when both bounds are supplied: {@code FIRST_ROWSET}
     * wins (MAXROWS is silently dropped). The two clauses have different
     * semantics — MAXROWS caps the result-set Mondrian materializes;
     * FIRST_ROWSET caps the rowset Mondrian streams back. Use FIRST_ROWSET
     * when the underlying warehouse can short-circuit on rowset count
     * (Snowflake, BigQuery), MAXROWS when you want Mondrian to do the
     * cap.
     */
    public ResultSet drillthrough(String queryName, int maxrows, Integer firstRowset, String returns) {
        OlapStatement stmt = null;
        try {
            ThinQuery query = context.get(queryName).getOlapQuery();
            final OlapConnection con =
                    olapDiscoverService.getNativeConnection(query.getCube().getConnection());
            stmt = con.createStatement();
            QueryGuardrails.applyQueryTimeout(stmt);
            // saiku#818 follow-up: Mondrian's MDX parser doesn't define FIRST_ROWSET,
            // so emitting it produced a 500 with an opaque "Error DRILLTHROUGH" message.
            // Route through DrillthroughMdxBuilder which falls back to MAXROWS on Mondrian.
            boolean isMondrian = SaikuMondrianHelper.isMondrianConnection(con);
            String mdx = DrillthroughMdxBuilder.build(query.getMdx(), maxrows, firstRowset, returns, isMondrian);
            return stmt.executeQuery(mdx);
        } catch (SQLException e) {
            throw new SaikuServiceException("Error DRILLTHROUGH: " + queryName, e);
        } finally {
            try {
                if (stmt != null) stmt.close();
            } catch (Exception e) {
            }
        }
    }

    /**
     * Column-discovery for drillthrough (saiku#774). Runs a
     * {@code DRILLTHROUGH MAXROWS 1} for the named query so the UI /
     * agent can populate a column picker before issuing a full
     * drillthrough with an explicit {@code RETURN} clause. Returns one
     * entry per column with the MDX-qualified label and the JDBC
     * type-name — the label is what {@code returns=} expects.
     */
    public List<Map<String, String>> drillthroughColumns(String queryName) {
        return drillthroughColumns(queryName, null);
    }

    /** As {@link #drillthroughColumns(String)}, with a {@code RETURN} clause. */
    public List<Map<String, String>> drillthroughColumns(String queryName, String returns) {
        OlapStatement stmt = null;
        ResultSet rs = null;
        try {
            ThinQuery query = context.get(queryName).getOlapQuery();
            final OlapConnection con =
                    olapDiscoverService.getNativeConnection(query.getCube().getConnection());
            stmt = con.createStatement();
            QueryGuardrails.applyQueryTimeout(stmt);
            // MAXROWS 1 is enough to populate the ResultSetMetaData;
            // MAXROWS 0 raises "out of bounds (0,0)" on some Mondrian
            // builds, so we deliberately fetch one row and discard.
            String mdx = "DRILLTHROUGH MAXROWS 1 " + query.getMdx();
            if (StringUtils.isNotBlank(returns)) {
                mdx += "\r\n RETURN " + returns;
            }
            rs = stmt.executeQuery(mdx);
            java.sql.ResultSetMetaData md = rs.getMetaData();
            int n = md.getColumnCount();
            List<Map<String, String>> out = new java.util.ArrayList<>(n);
            for (int c = 1; c <= n; c++) {
                Map<String, String> col = new java.util.LinkedHashMap<>();
                col.put("name", md.getColumnLabel(c));
                col.put("type", md.getColumnTypeName(c));
                out.add(col);
            }
            return out;
        } catch (SQLException e) {
            throw new SaikuServiceException("Error discovering drillthrough columns: " + queryName, e);
        } finally {
            try {
                if (rs != null) rs.close();
            } catch (Exception e) {
            }
            try {
                if (stmt != null) stmt.close();
            } catch (Exception e) {
            }
        }
    }

    /**
     * The unique name of the stored measure of a cell, or null if the query names none or a calculated
     * one. Without a position it is that of the first cell.
     */
    public String drillthroughMeasure(String queryName, List<Integer> cellPosition) {
        QueryContext qc = getContext(queryName);
        CellSet cs = qc == null ? null : qc.getOlapResult();
        if (cs == null) return null;
        List<Member> members = new ArrayList<>();
        for (int i = 0; i < cs.getAxes().size(); i++) {
            int ordinal = cellPosition != null && i < cellPosition.size() ? cellPosition.get(i) : 0;
            List<Position> positions = cs.getAxes().get(i).getPositions();
            if (ordinal >= 0 && ordinal < positions.size()) {
                members.addAll(positions.get(ordinal).getMembers());
            }
        }
        if (cs.getFilterAxis() != null) {
            cs.getFilterAxis().getPositions().forEach(p -> members.addAll(p.getMembers()));
        }
        for (Member member : members) {
            if (member instanceof Measure) {
                return member.isCalculated() ? null : member.getUniqueName();
            }
        }
        return null;
    }

    public boolean isMdxDrillthrough(ThinQuery query) {
        try {
            // saiku#861: detect DRILLTHROUGH MDX even when ThinQuery.type is
            // null (the JSON body /api/query/execute often omits it, and the
            // default constructor leaves the field null). Without this guard
            // the falls-through path hits Mondrian's
            // MondrianOlap4jStatement.parseQuery() which casts to (Query) →
            // ClassCastException because DRILLTHROUGH parses to a different
            // class.
            String mdx = query.getMdx();
            boolean isMdxMode = ThinQuery.Type.MDX.equals(query.getType())
                    || (query.getType() == null && mdx != null && !mdx.isBlank());
            if (isMdxMode) {
                SaikuCube cube = query.getCube();
                final OlapConnection con = olapDiscoverService.getNativeConnection(cube.getConnection());
                return SaikuMondrianHelper.isMondrianDrillthrough(con, mdx);
            }
        } catch (Exception | Error e) {
            log.warn("Error checking for DRILLTHROUGH: " + query.getName() + " DRILLTHROUGH MDX:" + query.getMdx(), e);
        }
        return false;
    }

    public ResultSet drillthrough(ThinQuery query) {
        OlapStatement stmt = null;
        try {
            SaikuCube cube = query.getCube();
            final OlapConnection con = olapDiscoverService.getNativeConnection(cube.getConnection());
            stmt = con.createStatement();
            QueryGuardrails.applyQueryTimeout(stmt);
            // saiku#2327: no stmt.setMaxRows — Mondrian's olap4j statement throws
            // UnsupportedOperationException from it, so the MDX MAXROWS cap below is the
            // bound (RestUtil.convert(ResultSet) caps the materialised rows too).
            // saiku#1914/#2420: the caller supplied raw DRILLTHROUGH with no server cap.
            // capRawDrillthrough clamps a MAXROWS bound into it and fails closed — a typed
            // rejection, not an unbounded execution — whenever the clamp cannot prove a
            // 1..ceiling bound (unterminated comment, garbage/zero bound, lexer
            // disagreement), and the capped statement is re-verified by Mondrian's parser.
            return stmt.executeQuery(DrillthroughMdxBuilder.capRawDrillthrough(con, query.getMdx(), 0));
        } catch (SQLException e) {
            throw new SaikuServiceException(
                    "Error DRILLTHROUGH: " + query.getMdx() + " DRILLTHROUGH MDX:" + query.getMdx(), e);
        } finally {
            try {
                if (stmt != null) stmt.close();
            } catch (Exception e) {
            }
        }
    }

    public DrillThroughResult drillthroughWithCaptions(
            String queryName, List<Integer> cellPosition, Integer maxrows, String returns) {
        QueryContext queryContext = context.get(queryName);
        SaikuCube saikuCube = queryContext.getOlapQuery().getCube();
        List<SaikuMember> measures = olapDiscoverService.getMeasures(saikuCube);
        CellSet cs = queryContext.getOlapResult();
        ResultSet drillthrough = drillthrough(queryName, cellPosition, maxrows, returns);
        try {
            return withCaptions(drillthrough, saikuCube, measures, cs, returns);
        } catch (RuntimeException | Error e) {
            // The caller never receives the ResultSet on this path, so close it here.
            if (drillthrough != null) {
                try {
                    drillthrough.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
            throw e;
        }
    }

    /**
     * saiku#2753: the engine decides which columns come back and in which order, so each heading
     * starts from its column's own name. {@code returns} and the query's result only supply captions.
     */
    private DrillThroughResult withCaptions(
            ResultSet drillthrough, SaikuCube saikuCube, List<SaikuMember> measures, CellSet cs, String returns) {
        Map<String, String> captions = StringUtils.isBlank(returns)
                ? DrillthroughUtils.levelCaptions(cs)
                : captionsOf(DrillthroughUtils.extractResultInfo(returns), saikuCube, measures);
        for (SaikuMember measure : measures) {
            captions.putIfAbsent(measure.getName(), measure.getCaption());
        }
        try {
            ResultSetMetaData columns = drillthrough.getMetaData();
            String[] headers = new String[columns.getColumnCount()];
            for (int i = 0; i < headers.length; i++) {
                String name = columns.getColumnLabel(i + 1);
                headers[i] = StringUtils.defaultIfBlank(captions.get(name), name);
            }
            return new DrillThroughResult(drillthrough, headers);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, String> captionsOf(List<ResultInfo> returned, SaikuCube saikuCube, List<SaikuMember> measures) {
        Map<String, String> captions = new HashMap<>();
        for (ResultInfo info : returned) {
            if (info instanceof MeasureResultInfo) {
                SaikuMember measure = DrillthroughUtils.findMeasure(measures, ((MeasureResultInfo) info).getName());
                DrillthroughUtils.addCaption(captions, measure.getName(), measure.getCaption());
            } else if (info instanceof DimensionResultInfo) {
                final DimensionResultInfo dri = (DimensionResultInfo) info;
                List<SaikuHierarchy> hierarchies = olapDiscoverService
                        .getDimension(saikuCube, dri.getDimension())
                        .getHierarchies();
                SaikuHierarchy hierarchy;
                try {
                    hierarchy = DrillthroughUtils.findHierarchy(hierarchies, dri.getHierarchy());
                } catch (Exception e) {
                    hierarchy =
                            DrillthroughUtils.findHierarchy(hierarchies, dri.getDimension() + "." + dri.getHierarchy());
                }
                SaikuLevel level = DrillthroughUtils.findLevel(hierarchy.getLevels(), dri.getLevel());
                DrillthroughUtils.addCaption(captions, level.getName(), level.getCaption());
            }
        }
        return captions;
    }

    public ResultSet drillthrough(String queryName, List<Integer> cellPosition, Integer maxrows, String returns) {
        OlapStatement stmt = null;
        try {
            QueryContext queryContext = context.get(queryName);
            ThinQuery query = queryContext.getOlapQuery();
            CellSet cs = queryContext.getOlapResult();
            SaikuCube cube = query.getCube();
            final OlapConnection con = olapDiscoverService.getNativeConnection(cube.getConnection());
            stmt = con.createStatement();
            QueryGuardrails.applyQueryTimeout(stmt);
            SelectNode sn = (new DefaultMdxParserImpl().parseSelect(query.getMdx()));
            String select = null;
            StringBuilder buf = new StringBuilder();
            if (sn.getWithList() != null && sn.getWithList().size() > 0) {
                buf.append("WITH \n");
                StringWriter sw = new StringWriter();
                ParseTreeWriter ptw = new ParseTreeWriter(sw);
                final PrintWriter pw = ptw.getPrintWriter();
                for (ParseTreeNode with : sn.getWithList()) {
                    with.unparse(ptw);
                    pw.println();
                }
                buf.append(sw.toString());
            }
            buf.append("SELECT (");
            for (int i = 0; i < cellPosition.size(); i++) {
                List<Member> members = cs.getAxes()
                        .get(i)
                        .getPositions()
                        .get(cellPosition.get(i))
                        .getMembers();
                for (int k = 0; k < members.size(); k++) {
                    Member m = members.get(k);
                    if (k > 0 || i > 0) {
                        buf.append(", ");
                    }
                    buf.append(m.getUniqueName());
                }
            }
            buf.append(") ON COLUMNS \r\n");
            buf.append("FROM [").append(cube.getName()).append("]\r\n");
            final Writer writer = new StringWriter();
            sn.getFilterAxis().unparse(new ParseTreeWriter(new PrintWriter(writer)));
            if (StringUtils.isNotBlank(writer.toString())) {
                // saiku#1714: this WHERE may carry a compound slicer (a set — e.g. two
                // members of the same dimension on the filter axis). The Mondrian fork
                // executes it correctly with exact totals, but returns its aggregated
                // drillthrough projection (grouped rows) instead of raw fact rows.
                // Pinned in DrillthroughIT.
                buf.append("WHERE ").append(writer.toString());
            }
            select = buf.toString();
            // saiku#1914: always emit a server-clamped MAXROWS. A client-supplied
            // maxrows <= 0 (or one above the ceiling) no longer yields a bare
            // DRILLTHROUGH, i.e. an unbounded fact-table scan.
            select = "DRILLTHROUGH MAXROWS " + QueryGuardrails.clampMaxRows(maxrows) + " " + select + "\r\n";
            if (StringUtils.isNotBlank(returns)) {
                select += "\r\n RETURN " + returns;
            }
            log.debug("Drill Through for query (" + queryName + ") : \r\n" + select);
            return stmt.executeQuery(select);
        } catch (Exception e) {
            throw new SaikuServiceException("Error DRILLTHROUGH: " + queryName, e);
        } finally {
            try {
                if (stmt != null) stmt.close();
            } catch (Exception e) {
            }
        }
    }

    public byte[] exportResultSetCsv(ResultSet rs) {
        return CsvExporter.exportCsv(rs);
    }

    public byte[] exportResultSetCsv(
            ResultSet rs,
            String delimiter,
            String enclosing,
            boolean printHeader,
            List<KeyValue<String, String>> additionalColumns) {
        return CsvExporter.exportCsv(rs, delimiter, enclosing, printHeader, additionalColumns);
    }

    public List<SimpleCubeElement> getResultMetadataMembers(
            String queryName,
            boolean preferResult,
            String hierarchyName,
            String levelName,
            String searchString,
            int searchLimit) {

        if (context.containsKey(queryName)) {
            CellSet cs = context.get(queryName).getOlapResult();
            List<SimpleCubeElement> members = new ArrayList<>();
            Set<Level> levels = new HashSet<>();
            boolean search = StringUtils.isNotBlank(searchString);
            preferResult = (preferResult && !search);
            searchString = search ? searchString.toLowerCase() : null;

            if (cs != null && preferResult) {
                for (CellSetAxis axis : cs.getAxes()) {
                    int posIndex = 0;
                    for (Hierarchy h : axis.getAxisMetaData().getHierarchies()) {
                        if (h != null
                                && (h.getUniqueName().equals(hierarchyName)
                                        || h.getName().equals(hierarchyName))) {
                            log.debug("Found hierarchy in the result: " + hierarchyName);
                            if (h.getLevels().size() == 1) {
                                break;
                            }
                            Set<Member> mset = new HashSet<>();
                            for (Position pos : axis.getPositions()) {
                                Member m = pos.getMembers().get(posIndex);
                                if (!m.getLevel().getLevelType().equals(org.olap4j.metadata.Level.Type.ALL)) {
                                    levels.add(m.getLevel());
                                }
                                if (m.getLevel().getUniqueName().equals(levelName)
                                        || m.getLevel().getName().equals(levelName)) {
                                    Member.Type t = m.getMemberType();
                                    mset.add(m);
                                }
                            }

                            members = ObjectUtil.convert2Simple(mset);
                            Collections.sort(members, new SaikuUniqueNameComparator());

                            break;
                        }
                        posIndex++;
                    }
                }
                log.debug("Found members in the result: " + members.size());
            }
            if (cs == null || !preferResult || members.size() == 0 || levels.size() == 1) {
                members = olapDiscoverService.getLevelMembers(
                        context.get(queryName).getOlapQuery().getCube(),
                        hierarchyName,
                        levelName,
                        searchString,
                        searchLimit);
            }
            return members;
        }
        return null;
    }

    private void calculateTotals(ThinQuery tq, CellDataSet result, CellSet cellSet, ICellSetFormatter formatter)
            throws Exception {
        if (ThinQuery.Type.QUERYMODEL.equals(tq.getType()) && formatter instanceof FlattenedCellSetFormatter) {
            Cube cub = olapDiscoverService.getNativeCube(tq.getCube());
            Query query = Fat.convert(tq, cub);

            QueryDetails details = query.getDetails();
            Measure[] selectedMeasures = new Measure[details.getMeasures().size()];

            for (int i = 0; i < selectedMeasures.length; i++) {
                selectedMeasures[i] = details.getMeasures().get(i);
            }

            result.setSelectedMeasures(selectedMeasures);

            // Reads cells: see OlapResultSetUtil.cellSet2Matrix.
            synchronized (cellSet) {
                int rowsIndex = 0;
                if (!cellSet.getAxes().get(0).getAxisOrdinal().equals(Axis.ROWS)) {
                    rowsIndex = (rowsIndex + 1) & 1;
                }

                final AxisInfo[] axisInfos = new AxisInfo[] {
                    new AxisInfo(cellSet.getAxes().get(rowsIndex)),
                    new AxisInfo(cellSet.getAxes().get((rowsIndex + 1) & 1))
                };
                List<TotalNode>[][] totals = new List[2][];
                TotalsListsBuilder builder = null;

                for (int index = 0; index < 2; index++) {
                    final int second = (index + 1) & 1;
                    TotalAggregator[] aggregators = new TotalAggregator[axisInfos[second].maxDepth + 1];

                    for (int i = 1; i < aggregators.length - 1; i++) {
                        List<String> aggs = query.getAggregators(axisInfos[second].uniqueLevelNames.get(i - 1));
                        String totalFunctionName = aggs != null && aggs.size() > 0 ? aggs.get(0) : null;
                        aggregators[i] = StringUtils.isNotBlank(totalFunctionName)
                                ? TotalAggregator.newInstanceByFunctionName(totalFunctionName)
                                : null;
                    }

                    List<String> aggs = query.getAggregators(
                            axisInfos[second].axis.getAxisOrdinal().name());
                    String totalFunctionName = aggs != null && aggs.size() > 0 ? aggs.get(0) : null;
                    aggregators[0] = TotalAggregator.newInstanceByFunctionName(totalFunctionName);
                    builder = new TotalsListsBuilder(
                            selectedMeasures, aggregators, cellSet, axisInfos[index], axisInfos[second], tq);
                    totals[index] = builder.buildTotalsLists();
                }

                result.setLeftOffset(axisInfos[0].maxDepth);
                result.setRowTotalsLists(totals[1]);
                result.setColTotalsLists(totals[0]);
            }
        }
    }

    public ThinQuery zoomIn(String queryName, List<List<Integer>> realPositions) {

        try {
            if (context.containsKey(queryName)) {
                CellSet cs = context.get(queryName).getOlapResult();
                ThinQuery old = context.get(queryName).getOlapQuery();
                Cube cub = olapDiscoverService.getNativeCube(old.getCube());
                Query q = Fat.convert(old, cub);

                if (cs == null) {
                    throw new SaikuServiceException("Cannot zoom in if last cellset is null");
                }
                if (realPositions == null || realPositions.size() == 0) {
                    throw new SaikuServiceException("Cannot zoom in if zoom in position is empty");
                }

                Map<Hierarchy, Set<Member>> memberSelection = new HashMap<>();
                for (List<Integer> position : realPositions) {
                    for (int k = 0; k < position.size(); k++) {
                        Position p = cs.getAxes().get(k).getPositions().get(position.get(k));
                        List<Member> members = p.getMembers();
                        for (Member m : members) {
                            Hierarchy h = m.getHierarchy();
                            if (!memberSelection.containsKey(h)) {
                                Set<Member> mset = new HashSet<>();
                                memberSelection.put(h, mset);
                            }
                            memberSelection.get(h).add(m);
                        }
                    }
                }

                for (Hierarchy h : memberSelection.keySet()) {
                    QueryHierarchy qh = q.getHierarchy(h);
                    for (QueryLevel ql : qh.getActiveQueryLevels()) {
                        ql.getInclusions().clear();
                        ql.getExclusions().clear();
                        ql.setMdxSetExpression(null);
                    }
                    for (Member m : memberSelection.get(h)) {
                        qh.includeMember(m);
                    }
                }
                ThinQuery tqAfter = Thin.convert(q, old.getCube());
                q = null;
                return tqAfter;
            } else {
                throw new SaikuServiceException("Cannot get query result from context: " + queryName);
            }

        } catch (Exception e) {
            throw new SaikuServiceException("Error zoom in on query: " + queryName, e);
        }
    }

    /**
     * Hierarchy-aware drill down (saiku#776): expand a single row in place by injecting the
     * clicked member's children as a nested rows-axis entry, leaving every other row untouched.
     *
     * <p>Unlike {@link #zoomIn}, which replaces a whole level's selection, this adds the child
     * level alongside the member's own level so the query hierarchy ends up with more than one
     * active level — {@link QueryHierarchy#needsHierarchize()} then makes the MDX generator wrap
     * the axis in {@code Hierarchize()}, which is what produces the nested "parent row followed by
     * its children" display instead of a flat replacement.
     *
     * @param queryName the query name
     * @param rowIndex the index of the row (on the last executed result's ROWS axis) to drill into
     * @return the freshly executed result, with the drilled member's children inserted beneath it
     */
    public CellDataSet drillDown(String queryName, int rowIndex) {
        QueryContext qc = context.get(queryName);
        if (qc == null) {
            throw new SaikuServiceException("Cannot get query result from context: " + queryName);
        }
        CellSet cs = qc.getOlapResult();
        ThinQuery old = qc.getOlapQuery();
        if (cs == null) {
            throw new SaikuServiceException("Cannot drill down if last cellset is null");
        }
        Member target = resolveRowMember(cs, rowIndex);
        List<SaikuMember> children = olapDiscoverService.getMemberChildren(old.getCube(), target.getUniqueName());
        if (children == null || children.isEmpty()) {
            throw new SaikuServiceException("Member " + target.getUniqueName() + " has no children to drill into");
        }
        try {
            Cube cub = olapDiscoverService.getNativeCube(old.getCube());
            Query q = Fat.convert(old, cub);
            // Fat.convert only rebuilds hierarchy placement and member selections from a
            // ThinQuery's structured queryModel. The query this drill starts from is raw MDX
            // (ThinQuery.Type.MDX, queryModel == null), so at this point every hierarchy in `q`
            // — including the one we're about to drill into — is still parked on its internal
            // "unused" pseudo-axis with nothing selected. Rehydrate every axis (not just ROWS:
            // an empty COLUMNS/measures axis makes Mondrian reject the query with "Axis 0 is
            // missing") from what the last cellset is actually showing before touching anything.
            seedQueryFromCellSet(q, cs);
            QueryHierarchy qh = q.getHierarchy(target.getHierarchy());
            // With two active levels on the same hierarchy, the MDX generator's default
            // "consistent" mode wraps every other level in Exists(..., <this level's set>)
            // so they only keep members related to it. That's right for "expand a whole
            // level", but here the child level holds just one row's children, so it would
            // collapse the parent level down to that single ancestor and drop every sibling
            // row. Disabling it keeps the levels independent: parent rows untouched, children
            // simply unioned in and nested under their parent by Hierarchize.
            qh.setConsistent(false);
            for (SaikuMember child : children) {
                qh.includeMember(child.getUniqueName());
            }
            ThinQuery tqAfter = Thin.convert(q, old.getCube());
            return execute(tqAfter);
        } catch (Exception e) {
            throw new SaikuServiceException("Error drilling down on query: " + queryName, e);
        }
    }

    /**
     * Collapse a row previously expanded by {@link #drillDown}: removes exactly the clicked
     * member's own children from its level's selection, leaving any other independently
     * drilled-down rows (siblings or elsewhere in the hierarchy) expanded.
     *
     * @param queryName the query name
     * @param rowIndex the index of the previously drilled-down parent row to collapse
     * @return the freshly executed result, with the drilled member's children removed
     */
    public CellDataSet drillUp(String queryName, int rowIndex) {
        QueryContext qc = context.get(queryName);
        if (qc == null) {
            throw new SaikuServiceException("Cannot get query result from context: " + queryName);
        }
        CellSet cs = qc.getOlapResult();
        ThinQuery old = qc.getOlapQuery();
        if (cs == null) {
            throw new SaikuServiceException("Cannot drill up if last cellset is null");
        }
        Member target = resolveRowMember(cs, rowIndex);
        List<SaikuMember> children = olapDiscoverService.getMemberChildren(old.getCube(), target.getUniqueName());
        if (children == null || children.isEmpty()) {
            throw new SaikuServiceException("Member " + target.getUniqueName() + " has no drilled-down children");
        }
        try {
            Cube cub = olapDiscoverService.getNativeCube(old.getCube());
            Query q = Fat.convert(old, cub);
            // See the matching comment in drillDown: rehydrate every axis from the last
            // cellset before editing anything, and keep any other still-expanded level on this
            // hierarchy from being Exists()-narrowed against this member's (former) children.
            seedQueryFromCellSet(q, cs);
            QueryHierarchy qh = q.getHierarchy(target.getHierarchy());
            qh.setConsistent(false);
            for (SaikuMember child : children) {
                qh.excludeMember(child.getUniqueName());
            }
            // If nothing else on the child level is still expanded, drop the level entirely
            // rather than leaving an empty active level behind — needsHierarchize() counts
            // active levels, not populated ones.
            for (QueryLevel ql : new ArrayList<>(qh.getActiveQueryLevels())) {
                if (ql.getLevel().getDepth() == target.getLevel().getDepth() + 1
                        && ql.getInclusions().isEmpty()) {
                    qh.excludeLevel(ql.getLevel());
                }
            }
            ThinQuery tqAfter = Thin.convert(q, old.getCube());
            return execute(tqAfter);
        } catch (Exception e) {
            throw new SaikuServiceException("Error drilling up on query: " + queryName, e);
        }
    }

    /**
     * Resolves the most specific (deepest, non-ALL) member of the ROWS-axis position at
     * {@code rowIndex} in the last executed cellset — the member a "drill this row" click refers
     * to when the row header crosses more than one hierarchy.
     */
    private Member resolveRowMember(CellSet cs, int rowIndex) {
        CellSetAxis rowsAxis = getAxis(cs, Axis.ROWS);
        if (rowsAxis == null
                || rowIndex < 0
                || rowIndex >= rowsAxis.getPositions().size()) {
            throw new SaikuServiceException("Invalid row index for drill: " + rowIndex);
        }
        Position pos = rowsAxis.getPositions().get(rowIndex);
        Member deepest = null;
        for (Member m : pos.getMembers()) {
            if (m == null || Level.Type.ALL.equals(m.getLevel().getLevelType())) {
                continue;
            }
            if (deepest == null || m.getLevel().getDepth() > deepest.getLevel().getDepth()) {
                deepest = m;
            }
        }
        if (deepest == null) {
            throw new SaikuServiceException("Cannot resolve a drillable member for row " + rowIndex);
        }
        return deepest;
    }

    /**
     * Rehydrates {@code q} (freshly returned by {@link Fat#convert}) from what the last executed
     * cellset is actually showing, axis by axis.
     *
     * <p>A brand-new {@link Query} starts every one of the cube's hierarchies parked on an
     * internal "unused" pseudo-axis, invisible to MDX generation. {@code Fat.convert} only moves
     * a hierarchy onto ROWS/COLUMNS/FILTER and selects its members when the source ThinQuery
     * carries a structured queryModel describing that placement — which a query executed
     * straight from raw MDX (ThinQuery.Type.MDX, queryModel == null, e.g. the query this drill
     * feature starts from) never has. Without this, every hierarchy drillDown/drillUp didn't
     * explicitly touch — including the measures on COLUMNS — stays on "unused" and vanishes from
     * the regenerated MDX entirely, which Mondrian then rejects for leaving a gap in the axis
     * numbering.
     *
     * <p>{@code moveHierarchy}/{@code includeMember} are both no-ops when a hierarchy is already
     * where it should be, so re-seeding a queryModel-origin query that {@code Fat.convert} already
     * populated correctly is harmless.
     */
    private void seedQueryFromCellSet(Query q, CellSet cs) throws OlapException {
        // Assign each hierarchy to exactly one axis — whichever axis its members are found on
        // first. A hierarchy should never legitimately span two axes of the same cellset, but
        // olap4j's slicer/FILTER axis can carry a context tuple with non-ALL default members
        // (e.g. the default measure) for hierarchies that are really seated elsewhere; grouping
        // globally instead of per-axis keeps that from fighting the axis a hierarchy was already
        // moved to, which QueryAxis#addHierarchy treats as an error rather than a no-op.
        Map<Hierarchy, Axis> axisByHierarchy = new LinkedHashMap<>();
        Map<Hierarchy, LinkedHashSet<String>> membersByHierarchy = new LinkedHashMap<>();
        for (CellSetAxis csAxis : cs.getAxes()) {
            Axis location = csAxis.getAxisOrdinal();
            if (location == null) {
                continue;
            }
            for (Position pos : csAxis.getPositions()) {
                for (Member m : pos.getMembers()) {
                    if (m == null || Level.Type.ALL.equals(m.getLevel().getLevelType())) {
                        continue;
                    }
                    Hierarchy hierarchy = m.getHierarchy();
                    Axis assigned = axisByHierarchy.computeIfAbsent(hierarchy, h -> location);
                    if (assigned.equals(location)) {
                        membersByHierarchy
                                .computeIfAbsent(hierarchy, h -> new LinkedHashSet<>())
                                .add(m.getUniqueName());
                    }
                }
            }
        }
        for (Map.Entry<Hierarchy, Axis> entry : axisByHierarchy.entrySet()) {
            QueryHierarchy qh = q.getHierarchy(entry.getKey());
            if (qh == null) {
                continue;
            }
            if (qh.getAxis() == null || !entry.getValue().equals(qh.getAxis().getLocation())) {
                q.moveHierarchy(qh, entry.getValue());
            }
            for (String uniqueName : membersByHierarchy.getOrDefault(entry.getKey(), new LinkedHashSet<>())) {
                qh.includeMember(uniqueName);
            }
        }
    }

    private CellSetAxis getAxis(CellSet cs, Axis axis) {
        for (CellSetAxis a : cs.getAxes()) {
            if (a.getAxisOrdinal().equals(axis)) {
                return a;
            }
        }
        return null;
    }

    public ThinQuery drillacross(String queryName, List<Integer> cellPosition, Map<String, List<String>> levels) {
        try {
            ThinQuery old = context.get(queryName).getOlapQuery();
            Cube cub = olapDiscoverService.getNativeCube(old.getCube());
            Query query = Fat.convert(old, cub);
            CellSet cs = context.get(queryName).getOlapResult();

            Set<Level> levelSet = new HashSet<>();
            if (cs == null) {
                throw new SaikuServiceException("Cannot drill across. Last CellSet empty");
            }
            for (int i = 0; i < cellPosition.size(); i++) {
                List<Member> members = cs.getAxes()
                        .get(i)
                        .getPositions()
                        .get(cellPosition.get(i))
                        .getMembers();
                for (Member m : members) {
                    QueryHierarchy qh = query.getHierarchy(m.getHierarchy());
                    if (qh.getHierarchy().getDimension().getName().equals("Measures")) {
                        Measure measure = query.getMeasure(m.getName());
                        boolean contains = false;
                        for (Measure existMeasure : query.getDetails().getMeasures()) {
                            if (existMeasure.getUniqueName().equals(measure.getUniqueName())) {
                                contains = true;
                                break;
                            }
                        }
                        if (!contains) {
                            query.getDetails().add(measure);
                        }
                    } else {
                        qh.clearSelection();
                        qh.clearFilters();
                        qh.clearSort();
                        query.moveHierarchy(qh, Axis.FILTER);
                        qh.includeMember(m);
                        levelSet.add(m.getLevel());
                    }
                }
            }
            boolean clearedMeasures = false;

            if (levels != null) {
                for (String key : levels.keySet()) {
                    String dimensionName = key.split("###")[0];

                    if ("Measures".equals(dimensionName)) {
                        if (!clearedMeasures) {
                            query.getDetails().getMeasures().clear();
                            clearedMeasures = true;
                        }
                        for (String measureName : levels.get(key)) {
                            Measure measure = query.getMeasure(measureName);
                            if (measure != null) {
                                query.getDetails().add(measure);
                            } else {
                                for (Measure m : cub.getMeasures()) {
                                    if (m.getUniqueName().equals(measureName)) {
                                        query.getDetails().add(m);
                                    }
                                }
                            }
                        }
                        continue;
                    }
                    String hierarchyName = key.split("###")[1];
                    Dimension d = cub.getDimensions().get(dimensionName);
                    Hierarchy h = d.getHierarchies().get(hierarchyName);
                    QueryHierarchy qh = query.getHierarchy(h);
                    for (Level l : h.getLevels()) {
                        for (String levelU : levels.get(key)) {
                            if (l.getUniqueName().equals(levelU) || l.getName().equals(levelU)) {
                                qh.includeLevel(l);
                            }
                        }
                    }
                    if (qh.getActiveQueryLevels().size() > 0) {
                        query.moveHierarchy(qh, Axis.ROWS);
                    }
                }
            }
            if (query.getDetails().getMeasures().size() == 0) {
                QueryHierarchy qh = query.getHierarchy("Measures");
                Member defaultMeasure = qh.getHierarchy().getDefaultMember();
                query.getDetails().add(query.getMeasure(defaultMeasure.getName()));
            }
            return Thin.convert(query, old.getCube());
        } catch (Exception e) {
            throw new SaikuServiceException("Error drilling across: " + queryName, e);
        }
    }

    public boolean isOldQuery(String xml) {
        return StringUtils.isNotBlank(xml) && xml.trim().startsWith("<?xml");
    }

    public ThinQuery convertQuery(String xml) throws Exception {
        if (StringUtils.isNotBlank(xml) && xml.trim().startsWith("<?xml")) {
            QueryDeserializer qd = new QueryDeserializer();
            SaikuCube scube = qd.getFakeCube(xml);
            OlapConnection con = olapDiscoverService.getNativeConnection(scube.getConnection());
            IQuery query = qd.unparse(xml, con);

            if (QueryType.QM.equals(query.getType())) {
                OlapQuery qr = (OlapQuery) query;
                Query sQ = QueryConverter.convertQuery(qr.getQuery());
                SaikuCube converted = ObjectUtil.convert(scube.getConnection(), sQ.getCube());
                return Thin.convert(sQ, converted);
            } else {
                SaikuCube converted =
                        ObjectUtil.convert(scube.getConnection(), olapDiscoverService.getNativeCube(scube));
                return new ThinQuery(query.getName(), converted, query.getMdx());
            }
        }
        return null;
    }
}
