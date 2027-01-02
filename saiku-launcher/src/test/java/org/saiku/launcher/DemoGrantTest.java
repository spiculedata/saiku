/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.saiku.launcher.SaikuLauncher.ServeCommand;

/** saiku#2802: the public grant of the demo query does not outlive demo mode. */
public class DemoGrantTest {

    private static final String DEMO = "\"query:/homes/admin/FoodMartTrend.saiku\":{\"grantedBy\":\"admin\"}";
    private static final String OWN = "\"query:/own.saiku\":{\"grantedBy\":\"jane\"}";

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void theGrantOfTheDemoIsWithdrawnOnceAndOthersStay() throws Exception {
        Path home = folder.getRoot().toPath();
        Path grants = home.resolve("embed-public.json");
        Files.writeString(grants, "{" + DEMO + "," + OWN + "}");
        ServeCommand.withdrawDemoGrant(home);
        assertEquals("{" + OWN + "}", Files.readString(grants));

        Files.writeString(grants, "{" + DEMO + "}");
        ServeCommand.withdrawDemoGrant(home);
        assertTrue("granted again on purpose", Files.readString(grants).contains("FoodMartTrend"));
    }

    @Test
    public void anUnreadableFileIsLeftAlone() throws Exception {
        Path home = folder.getRoot().toPath();
        Files.writeString(home.resolve("embed-public.json"), "{oops");
        ServeCommand.withdrawDemoGrant(home);
        assertEquals("{oops", Files.readString(home.resolve("embed-public.json")));
        assertFalse(Files.exists(home.resolve("data")));
    }
}
