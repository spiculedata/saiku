/*
 *   Copyright 2026 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.rest.resources.quickstart;

import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

/** saiku#2786: without its user service the upload skips its own admin check. */
public class QuickstartWiringTest {

    @Test
    public void theUploadHasItsAdminCheck() throws Exception {
        String beans = Files.readString(Path.of("../../saiku-webapp/src/main/webapp/WEB-INF/saiku-beans.xml"));
        int start = beans.indexOf("<bean id=\"quickstartResource\"");
        String bean = beans.substring(start, beans.indexOf("</bean>", start));
        assertTrue(bean, bean.contains("<property name=\"userService\" ref=\"userServiceBean\"/>"));
    }
}
