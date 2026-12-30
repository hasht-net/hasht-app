package net.hasht.app;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MainDocumentTest {
    private static final String ORIGIN = "https://chat.test";

    @Test public void accountSetupWorksBeforeWebViewPublishesItsInitialUrl() {
        MainDocument document = new MainDocument(ORIGIN);
        assertTrue(document.allowsAccountSetup(null));
        assertTrue(document.allowsAccountSetup(ORIGIN + ":443/chat"));
        assertFalse(document.allowsAccountSetup("https://chat.test:8443/"));
    }

    @Test public void accountSetupFailsWhenEitherUrlIsForeignOrTheTrackedUrlIsUnknown() {
        MainDocument document = new MainDocument(ORIGIN);
        document.navigatingTo("https://sso.test");
        assertFalse(document.allowsAccountSetup(ORIGIN));
        assertFalse(document.allowsAccountSetup(null));
        document.navigatingTo(ORIGIN);
        assertFalse(document.allowsAccountSetup("https://sso.test"));
        assertTrue(document.allowsAccountSetup(ORIGIN));
        document.navigatingTo(null);
        assertFalse(document.allowsAccountSetup(null));
        assertFalse(document.allowsAccountSetup(ORIGIN));
        assertFalse(new MainDocument(null).allowsAccountSetup(null));
    }

    @Test public void asyncRepliesRequireTheSameGenerationEvenAfterASameOriginReload() {
        MainDocument document = new MainDocument(ORIGIN);
        long initial = document.generation();
        assertTrue(document.matches(initial, ORIGIN));
        assertFalse(document.matches(initial, null));
        document.navigatingTo(ORIGIN);
        assertFalse(document.matches(initial, ORIGIN));
        assertTrue(document.matches(document.generation(), ORIGIN + "/chat"));
    }
}
