/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.service.ossie;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.saiku.datasources.connection.IConnectionManager;
import org.saiku.datasources.connection.ISaikuConnection;
import org.saiku.olap.dto.resultset.AbstractBaseCell;
import org.saiku.olap.dto.resultset.CellDataSet;
import org.saiku.olap.dto.resultset.DataCell;
import org.saiku.olap.dto.resultset.MemberCell;
import org.saiku.olap.query2.OssieQueryModel;
import org.saiku.olap.query2.ThinQuery;
import org.saiku.olap.util.QueryGuardrails;
import org.saiku.service.olap.OlapDiscoverService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Execute a shelf-state query against an Ossie datasource. Sibling to the MDX-flavoured
 * {@code ThinQueryService} — the same conceptual role, but the query language is SQL and the
 * return envelope is synthesised from a JDBC ResultSet rather than an olap4j CellSet.
 *
 * <p>Flow:
 *
 * <ol>
 *   <li>Resolve the semantic model via {@link OssieDiscoverService} — needed for metric
 *       expressions during translation.
 *   <li>Translate the shelf state to SQL via {@link OssieShelfSqlTranslator}.
 *   <li>Acquire the underlying Calcite {@link Connection} through the shared
 *       {@link IConnectionManager}.
 *   <li>Execute the SQL, project the result set into a {@link CellDataSet} shaped so the
 *       existing frontend cellset renderer displays it unchanged. Header row = column names as
 *       {@link MemberCell}s. Body rows = {@link MemberCell}s for dimension values, {@link
 *       DataCell}s for metric values.
 * </ol>
 */
public class OssieQueryService {

    private static final Logger log = LoggerFactory.getLogger(OssieQueryService.class);

    private OssieDiscoverService discoverService;
    private OlapDiscoverService olapDiscoverService;

    private final OssieShelfSqlTranslator translator = new OssieShelfSqlTranslator();

    public void setOssieDiscoverService(OssieDiscoverService s) {
        this.discoverService = s;
    }

    public void setOlapDiscoverService(OlapDiscoverService s) {
        this.olapDiscoverService = s;
    }

    /**
     * The caller's granted authorities, read from {@link SecurityContextHolder} (saiku#1393). Local
     * to this service — analogous readers already exist in {@code SecurityAwareConnectionManager}
     * and {@code AsyncQueryService} — rather than a shared cross-module utility, since {@code
     * org.saiku.web.rest.util.SessionRoles} lives in {@code saiku-web}, which depends on this
     * module, not the other way round. An absent, unauthenticated, or anonymous principal yields an
     * empty set (fail-closed: no role is ever granted to an unauthenticated caller).
     */
    static Set<String> getSpringRoles() {
        Authentication auth = SecurityContextHolder.getContext() == null
                ? null
                : SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !auth.isAuthenticated() || auth instanceof AnonymousAuthenticationToken) {
            return Set.of();
        }
        Set<String> roles = new LinkedHashSet<>();
        for (GrantedAuthority a : auth.getAuthorities()) {
            if (a != null && a.getAuthority() != null) roles.add(a.getAuthority());
        }
        return roles;
    }

    /**
     * The warehouse JDBC URL of an Ossie connection, so the translator can decide how string
     * literals must be treated for that dialect (saiku#2319). Null when it cannot be resolved,
     * which the translator treats as an unknown (backslash-escaping) dialect.
     */
    private String warehouseJdbcUrl(String connectionName) {
        try {
            ISaikuConnection conn = olapDiscoverService.getConnectionManager().getConnection(connectionName);
            return conn == null || conn.getProperties() == null
                    ? null
                    : conn.getProperties().getProperty(ISaikuConnection.URL_KEY);
        } catch (Exception e) {
            log.debug("could not resolve the warehouse URL of '{}': {}", connectionName, e.getMessage());
            return null;
        }
    }

    /**
     * Translate {@code model} into the SQL string that {@link #execute} would dispatch, without
     * touching the connection or running anything. Powers the workbench's "Show SQL" affordance
     * so users can inspect the SQL their shelf state produces.
     */
    public String previewSql(OssieQueryModel model) {
        if (model == null) throw new IllegalArgumentException("OssieQueryModel is required");
        String connectionName = model.getConnection();
        if (connectionName == null || connectionName.isBlank()) {
            throw new IllegalArgumentException("OssieQueryModel.connection is required");
        }
        OssieModelDto semantic = discoverService.getModel(connectionName);
        return translator.translate(
                model, semantic, getSpringRoles(), warehouseJdbcUrl(connectionName), columnTypes(connectionName));
    }

    /**
     * The live connection's column types, used to type filter literals on fields the model
     * declares no datatype for (saiku#2730). {@link OssieColumnTypes#NONE} (quote everything
     * undeclared) when the connection isn't available, e.g. for a preview while it is down.
     */
    private OssieColumnTypes columnTypes(String connectionName) {
        try {
            ISaikuConnection conn = olapDiscoverService.getConnectionManager().getConnection(connectionName);
            return conn == null ? OssieColumnTypes.NONE : CalciteColumnTypes.of(conn.getConnection());
        } catch (Exception e) {
            log.warn("Could not read the column types of '{}': {}", connectionName, e.getMessage());
            return OssieColumnTypes.NONE;
        }
    }

    /**
     * Execute the OSSIE-typed query on {@code tq}. Callers guarantee {@code tq.queryType == OSSIE}
     * and that {@code tq.ossieQueryModel} is populated.
     */
    public CellDataSet execute(ThinQuery tq) throws Exception {
        OssieQueryModel model = tq.getOssieQueryModel();
        if (model == null) {
            throw new IllegalArgumentException(
                    "ThinQuery queryType=OSSIE requires an ossieQueryModel — none present on '" + tq.getName() + "'");
        }
        String connectionName = model.getConnection();
        if (connectionName == null || connectionName.isBlank()) {
            throw new IllegalArgumentException("OssieQueryModel.connection is required");
        }
        OssieModelDto semantic = discoverService.getModel(connectionName);
        String sql = translator.translate(
                model, semantic, getSpringRoles(), warehouseJdbcUrl(connectionName), columnTypes(connectionName));
        int requested = model.getLimit() == null ? 0 : model.getLimit();
        int maxRows = QueryGuardrails.clampMaxRows(requested);
        if (requested <= 0) {
            sql += " LIMIT " + maxRows;
        }
        log.info("Ossie execute (query='{}', connection='{}'): {}", tq.getName(), connectionName, sql);

        long startMs = System.currentTimeMillis();
        ISaikuConnection saikuConn = olapDiscoverService.getConnectionManager().getConnection(connectionName);
        if (saikuConn == null) {
            throw new IllegalStateException("No live connection registered for '" + connectionName + "'");
        }
        Connection calcite = saikuConn.getConnection();
        if (calcite == null) {
            throw new IllegalStateException(
                    "Connection '" + connectionName + "' is not initialised — check safemode / disabled flags");
        }
        try (Statement stmt = calcite.createStatement()) {
            stmt.setMaxRows(maxRows);
            QueryGuardrails.applyQueryTimeout(stmt);
            try (ResultSet rs = stmt.executeQuery(sql)) {
                CellDataSet result = toCellDataSet(rs, model);
                result.setRuntime((int) (System.currentTimeMillis() - startMs));
                return result;
            }
        }
    }

    /**
     * Project a JDBC {@link ResultSet} into the {@link CellDataSet} shape the existing MDX
     * CellsetTable renders. Header row is column names as {@link MemberCell}s. Body cells:
     * {@link MemberCell} for dimension columns (rows + columns shelves), {@link DataCell} for
     * metric columns (values shelf). Ordering: dims first (rows then columns), then metrics —
     * mirrors the {@code SELECT} order in {@link OssieShelfSqlTranslator}.
     */
    CellDataSet toCellDataSet(ResultSet rs, OssieQueryModel model) throws Exception {
        ResultSetMetaData meta = rs.getMetaData();
        int columnCount = meta.getColumnCount();
        int dimensionCount = model.getRows().size() + model.getColumns().size();

        // Header row: one MemberCell per column, carrying its display name.
        AbstractBaseCell[][] header = new AbstractBaseCell[1][columnCount];
        for (int i = 0; i < columnCount; i++) {
            MemberCell mc = new MemberCell(false, false);
            mc.setRawValue(meta.getColumnLabel(i + 1));
            mc.setFormattedValue(meta.getColumnLabel(i + 1));
            header[0][i] = mc;
        }

        // Body rows.
        List<AbstractBaseCell[]> rows = new ArrayList<>();
        while (rs.next()) {
            AbstractBaseCell[] row = new AbstractBaseCell[columnCount];
            for (int i = 0; i < columnCount; i++) {
                Object value = rs.getObject(i + 1);
                String formatted = value == null ? "" : value.toString();
                if (i < dimensionCount) {
                    MemberCell mc = new MemberCell(false, false);
                    mc.setRawValue(formatted);
                    mc.setFormattedValue(formatted);
                    row[i] = mc;
                } else {
                    DataCell dc = new DataCell(true, false, new ArrayList<>());
                    if (value instanceof Number) {
                        dc.setRawNumber(((Number) value).doubleValue());
                    }
                    dc.setRawValue(formatted);
                    dc.setFormattedValue(formatted);
                    row[i] = dc;
                }
            }
            rows.add(row);
        }

        AbstractBaseCell[][] body = rows.toArray(new AbstractBaseCell[0][]);
        CellDataSet ds = new CellDataSet(columnCount, rows.size());
        ds.setCellSetHeaders(header);
        ds.setCellSetBody(body);
        return ds;
    }
}
