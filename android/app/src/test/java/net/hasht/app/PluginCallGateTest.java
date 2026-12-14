package net.hasht.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PluginCallGateTest {
    @Test public void deniesPrivilegedCoreCalls() {
        for (String plugin : new String[] { "WebView", "CapacitorHttp", "CapacitorCookies", "Preferences", "Browser" }) {
            assertFalse(plugin, PluginCallGate.allows(true, plugin, "get"));
        }
        assertFalse(PluginCallGate.allows(true, "Keyboard", "setResizeMode"));
        assertTrue(PluginCallGate.allows(true, "NativeAuth", "signIn"));
        assertTrue(PluginCallGate.allows(false, "ServerConfig", "list"));
    }

    @Test public void retainsAppVersionButDoesNotExposeIncomingLinks() {
        assertTrue(PluginCallGate.allows(true, "App", "getInfo"));
        for (boolean instance : new boolean[] { true, false }) {
            assertFalse(PluginCallGate.allows(instance, "App", "addListener"));
            assertFalse(PluginCallGate.allows(instance, "App", "getLaunchUrl"));
        }
    }
}
