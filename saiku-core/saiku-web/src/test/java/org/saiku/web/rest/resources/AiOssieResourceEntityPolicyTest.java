/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.resources;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import jakarta.ws.rs.core.Response;
import java.util.Map;
import java.util.function.Function;
import org.junit.Test;
import org.saiku.service.olap.ai.AiDataKind;
import org.saiku.service.olap.ai.AiPolicy;
import org.saiku.service.olap.ai.AiPolicyGuard;
import org.saiku.service.olap.ai.AiPolicyViolation;
import org.saiku.service.ossie.OssieDiscoverService;
import org.saiku.service.ossie.OssieGraphService;
import org.saiku.service.ossie.OssieModelDto;
import org.saiku.service.util.exception.SaikuAccessDeniedException;

/** The endpoints about single entities return rows of the warehouse, so they follow the same rules. */
public class AiOssieResourceEntityPolicyTest {

    private static final Map<String, Function<AiOssieResource, Response>> ENDPOINTS = Map.of(
            "graph", r -> r.graph("KYC", "KYC", "1", 1),
            "search", r -> r.search("KYC", "KYC", "acme", 5),
            "entity", r -> r.entity("KYC", "KYC", "1"),
            "signals", r -> r.signals("KYC", "KYC", 5, 5));

    private static AiOssieResource resource(AiPolicy policy) {
        AiOssieResource r = new AiOssieResource();
        r.setAiPolicyGuard(new AiPolicyGuard(policy));
        OssieDiscoverService discover = new OssieDiscoverService() {
            @Override
            public OssieModelDto getModel(String connectionName) {
                if (!connectionName.equals("KYC")) throw new SaikuAccessDeniedException("secret-name");
                OssieModelDto model = new OssieModelDto();
                model.setName("KYC");
                return model;
            }
        };
        r.setOssieDiscoverService(discover);
        OssieGraphService graph = new OssieGraphService();
        graph.setOssieDiscoverService(discover);
        r.setOssieGraphService(graph);
        return r;
    }

    @Test
    public void rowsNeedTheFullPolicy() {
        ENDPOINTS.forEach((name, call) -> {
            for (AiPolicy policy : new AiPolicy[] {AiPolicy.SCHEMA_ONLY, AiPolicy.AGGREGATED}) {
                AiPolicyViolation v = assertThrows(name, AiPolicyViolation.class, () -> call.apply(resource(policy)));
                assertEquals(name, AiDataKind.RAW_ROW_DATA, v.getKind());
            }
        });
    }

    @Test
    public void anotherModelNameIsRefused() {
        Response resp = resource(AiPolicy.FULL).search("KYC", "Other", "acme", 5);
        assertEquals(400, resp.getStatus());
    }

    @Test
    public void aDeniedDatasourceIsA403WithoutDetails() {
        Response resp = resource(AiPolicy.FULL).search("Hidden", "KYC", "acme", 5);
        assertEquals(403, resp.getStatus());
        assertEquals(Map.of("error", "FORBIDDEN", "message", "Access denied"), resp.getEntity());
    }
}
