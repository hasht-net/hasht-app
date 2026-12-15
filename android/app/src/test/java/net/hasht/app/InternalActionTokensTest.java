package net.hasht.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class InternalActionTokensTest {
    @Test public void dispatchesOnlyIssuedTokenForMatchingAction() {
        InternalActionTokens<String> tokens = new InternalActionTokens<>();
        String token = tokens.issue("notification", "native payload", 0);
        assertNull(tokens.consume("notification", null, 1));
        assertNull(tokens.consume("notification", "not issued", 1));
        assertNull(tokens.consume("shortcut", token, 1));
        assertEquals("native payload", tokens.consume("notification", token, 1));
        assertNull(tokens.consume("notification", token, 2));
    }

    @Test public void expiredTokensDoNotDispatch() {
        InternalActionTokens<String> tokens = new InternalActionTokens<>();
        assertNull(tokens.consume("shortcut", tokens.issue("shortcut", "route", 0), 60_000));
    }
}
