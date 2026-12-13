package net.hasht.app;

import static org.junit.Assert.*;
import org.junit.Test;

public class HandOffThemeTest {
    @Test public void matchingEntryKeepsLightAndDarkThroughActivityRecreation() {
        ServerConfigPlugin.HandOffTheme theme = new ServerConfigPlugin.HandOffTheme();
        for (boolean dark : new boolean[] { false, true }) {
            theme.begin("a", dark);
            assertEquals(Boolean.valueOf(dark), theme.darkFor("a")); // applySavedTheme
            assertEquals(Boolean.valueOf(dark), theme.darkFor("a")); // recovery's savedThemeDark
        }
    }

    @Test public void switchingServersDiscardsTheOverride() {
        ServerConfigPlugin.HandOffTheme theme = new ServerConfigPlugin.HandOffTheme();
        theme.begin("a", false);
        assertNull(theme.darkFor("b"));
        assertNull("a later return must not resurrect it", theme.darkFor("a"));
    }

    @Test public void sameOriginAccountsStillHaveDifferentEntryIds() {
        // Both entries can have url=https://chat.example.com; only their IDs matter here.
        ServerConfigPlugin.HandOffTheme theme = new ServerConfigPlugin.HandOffTheme();
        theme.begin("account-a", false);
        assertNull(theme.darkFor("account-b"));
    }

    @Test public void pickerAndReportedThemeClearTheOverride() {
        ServerConfigPlugin.HandOffTheme theme = new ServerConfigPlugin.HandOffTheme();
        theme.begin("a", true);
        assertNull(theme.darkFor(null));
        assertNull(theme.darkFor("a"));
        theme.begin("a", true);
        theme.clear();
        assertNull(theme.darkFor("a"));
    }
}
