package net.hasht.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PluginCallGateTest {
    @org.junit.Test public void pickerBridgeRejectsForeignDocuments() {
        assertTrue(PluginCallGate.allowsDocument("http://localhost", "http://localhost/picker"));
        assertFalse(PluginCallGate.allowsDocument("http://localhost", "https://elsewhere.example/"));
        assertFalse(PluginCallGate.allowsDocument("http://localhost", null));
    }
    @Test public void deniesPrivilegedCoreCalls() {
        for (String plugin : new String[] { "WebView", "CapacitorHttp", "CapacitorCookies", "Preferences", "Browser" }) {
            assertFalse(plugin, PluginCallGate.allows(true, plugin, "get"));
        }
        assertFalse(PluginCallGate.allows(true, "Keyboard", "setResizeMode"));
        assertTrue(PluginCallGate.allows(false, "ServerConfig", "list"));
    }

    @Test public void nativeAuthCannotUseTheGenericReplyChannel() {
        for (boolean instance : new boolean[] { true, false }) {
            assertFalse(PluginCallGate.allows(instance, "NativeAuth", "signIn"));
            assertFalse(PluginCallGate.allows(instance, "NativeAuth", "takePendingAuth"));
        }
    }

    @Test public void retainsAppVersionButDoesNotExposeIncomingLinks() {
        assertTrue(PluginCallGate.allows(true, "App", "getInfo"));
        for (boolean instance : new boolean[] { true, false }) {
            assertFalse(PluginCallGate.allows(instance, "App", "addListener"));
            assertFalse(PluginCallGate.allows(instance, "App", "getLaunchUrl"));
        }
    }

    @Test public void serverManagementCallsRequirePicker() {
        for (String method : new String[] { "list", "add", "remove", "rename", "setDefault", "connect", "probe" }) {
            assertFalse(method, PluginCallGate.allows(true, "ServerConfig", method));
            assertTrue(method, PluginCallGate.allows(false, "ServerConfig", method));
        }
    }

    @Test public void retainsInstanceServerConfigCalls() {
        for (String method : new String[] { "setAccount", "signOut", "openAttachment", "saveAttachment",
                "openSecurityManagement", "openSecuritySettings", "runSecurityStepUp", "cancelSecurityStepUp", "setTheme", "reset", "getLinkMode", "setLinkMode" }) {
            assertTrue(method, PluginCallGate.allows(true, "ServerConfig", method));
        }
    }
}
