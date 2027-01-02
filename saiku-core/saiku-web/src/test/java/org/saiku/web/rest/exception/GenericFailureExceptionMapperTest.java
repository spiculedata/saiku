/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.exception;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import jakarta.ws.rs.core.Response;
import org.junit.Test;

public class GenericFailureExceptionMapperTest {

    /** saiku#2797 */
    @Test
    public void theTextOfTheExceptionStaysInTheLog() {
        Response response = new GenericFailureExceptionMapper()
                .toResponse(new IllegalStateException("jdbc:postgresql://db/dw?password=hunter2"));
        String body = String.valueOf(response.getEntity());
        assertEquals(500, response.getStatus());
        assertTrue(body, body.contains("see the server log for ref ") || body.contains("See the server log for ref "));
        assertFalse(body, body.contains("hunter2"));
    }
}
