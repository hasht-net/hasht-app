package net.hasht.app;

import static org.junit.Assert.*;
import org.junit.Test;

/** Same cases and copy as scripts/probe-ios-test/main.swift. */
public class ProbeRedirectTest {
    private static final String HEALTH = "https://example.com/api/health";
    private static final String NOT_HASHT = "That address doesn't look like a Hasht server.";

    private static String redirects(String origin) {
        return "That address redirects to " + origin + " — use that address instead.";
    }

    private static void expect(int status, String location, String want) {
        assertEquals(String.valueOf(location), want, ServerConfigPlugin.probeRedirectMessage(HEALTH, location, status));
    }

    @Test public void namesAnotherOrigin() {
        expect(301, "https://chat.example.com/api/health", redirects("https://chat.example.com"));
        expect(302, "https://chat.example.com:443/x?y#z", redirects("https://chat.example.com"));
        expect(308, "https://chat.example.com:8443/", redirects("https://chat.example.com:8443"));
        expect(307, "//chat.example.com/api/health", redirects("https://chat.example.com"));
        expect(301, "https://Chat.Example.COM./", redirects("https://chat.example.com"));
        expect(301, "https://[::1]:8443/", redirects("https://[::1]:8443"));
        expect(301, "http://example.com/api/health", redirects("http://example.com"));
    }

    @Test public void sameOriginIsNotHasht() {
        expect(301, "/login", NOT_HASHT);
        expect(302, "https://example.com:443/api/health/", NOT_HASHT);
    }

    // ProbeName: the same cases as the iOS host test.
    @Test public void probeNameUnwantedReturnsAtOnce() {
        long began = ServerConfigPlugin.ProbeName.nowMs();
        assertNull(new ServerConfigPlugin.ProbeName(false).await());
        assertTrue(ServerConfigPlugin.ProbeName.nowMs() - began < 500);
    }

    @Test public void probeNameReturnedAsItArrives() throws Exception {
        ServerConfigPlugin.ProbeName name = new ServerConfigPlugin.ProbeName(true);
        new Thread(() -> {
            try { Thread.sleep(100); } catch (InterruptedException ignored) { }
            name.finish("Acme");
        }).start();
        long began = ServerConfigPlugin.ProbeName.nowMs();
        assertEquals("Acme", name.await());
        assertTrue(ServerConfigPlugin.ProbeName.nowMs() - began < 1000);
        name.finish("Later");
        assertEquals("first answer wins", "Acme", name.await());
    }

    @Test public void probeNameStalledGivesUpAtTheBudget() {
        long start = ServerConfigPlugin.ProbeName.nowMs() - (ServerConfigPlugin.ProbeName.BUDGET_MS - 200);
        long began = ServerConfigPlugin.ProbeName.nowMs();
        assertNull(new ServerConfigPlugin.ProbeName(true, start).await());
        assertTrue(ServerConfigPlugin.ProbeName.nowMs() - began < 1000);
        assertEquals("budget is 3 s, as iOS", 3000, ServerConfigPlugin.ProbeName.BUDGET_MS);
    }

    @Test public void unusableLocationReportsTheStatus() {
        expect(302, null, "That server returned 302.");
        expect(302, "  ", "That server returned 302.");
        expect(303, "mailto:admin@example.com", "That server returned 303.");
    }
}
