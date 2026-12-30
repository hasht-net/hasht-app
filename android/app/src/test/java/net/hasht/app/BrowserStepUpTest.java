package net.hasht.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class BrowserStepUpTest {
    private static final String FIRST = "ab".repeat(32);
    private static final String SECOND = "cd".repeat(32);
    private static final String CODE = "ef".repeat(32);
    private final BrowserStepUp stepUps = new BrowserStepUp();
    private final List<String> first = new ArrayList<>();
    private final List<String> second = new ArrayList<>();

    private static DeepLinks.StepUpCallback code(String state) {
        return DeepLinks.stepUpCallback("hasht://step-up?code=" + CODE + "&state=" + state);
    }

    @Test public void supersededAuthTabCannotResolveOrCancelItsReplacement() {
        BrowserStepUp.Request old = stepUps.start(FIRST, true, first::add);
        BrowserStepUp.Request next = stepUps.start(SECOND, true, second::add);

        stepUps.onTabClosed(old, null);
        stepUps.onTabClosed(old, code(FIRST));
        assertEquals(Collections.singletonList(null), first);
        assertTrue(second.isEmpty());

        stepUps.onTabClosed(next, code(SECOND));
        assertEquals(Collections.singletonList(CODE), second);
    }

    @Test public void cancelledAuthTabCannotCancelNewAuthTab() {
        BrowserStepUp.Request old = stepUps.start(FIRST, true, first::add);
        stepUps.cancel();
        BrowserStepUp.Request next = stepUps.start(SECOND, true, second::add);

        stepUps.onTabClosed(old, null);
        assertTrue(second.isEmpty());

        stepUps.onTabClosed(next, code(SECOND));
        assertEquals(Collections.singletonList(null), first);
        assertEquals(Collections.singletonList(CODE), second);
    }

    @Test public void staleCustomTabClosureAndLinkCannotCancelNewCustomTab() {
        BrowserStepUp.Request old = stepUps.start(FIRST, false, first::add);
        BrowserStepUp.Request next = stepUps.start(SECOND, false, second::add);

        stepUps.onTabClosed(old, null);
        stepUps.onLink(DeepLinks.stepUpCallback("hasht://step-up?cancelled=1&state=" + FIRST));
        assertTrue(second.isEmpty());

        stepUps.onTabClosed(next, null);
        assertEquals(Collections.singletonList(null), second);
    }

    @Test public void matchedCustomTabLinkWinsOverDelayedClosure() {
        BrowserStepUp.Request current = stepUps.start(FIRST, false, first::add);
        stepUps.onLink(code(FIRST));
        stepUps.onTabClosed(current, null);
        assertEquals(Collections.singletonList(CODE), first);
    }

    @Test public void resumeCancelsMinimizedCustomTab() {
        BrowserStepUp.Request request = stepUps.start(FIRST, false, first::add);
        BrowserStepUp.Request waiting = stepUps.waitingCustomTab();
        assertSame(request, waiting);

        stepUps.onTabClosed(waiting, null);
        assertEquals(Collections.singletonList(null), first);
        assertNull(stepUps.waitingCustomTab());
    }

    @Test public void delayedResumeCannotCancelReplacementCustomTab() {
        stepUps.start(FIRST, false, first::add);
        BrowserStepUp.Request waiting = stepUps.waitingCustomTab();
        BrowserStepUp.Request next = stepUps.start(SECOND, false, second::add);

        stepUps.onTabClosed(waiting, null);
        assertEquals(Collections.singletonList(null), first);
        assertTrue(second.isEmpty());
        assertSame(next, stepUps.waitingCustomTab());
        stepUps.onLink(code(SECOND));
        assertEquals(Collections.singletonList(CODE), second);
    }

    @Test public void resumeDoesNotCancelAuthTab() {
        stepUps.start(FIRST, true, first::add);
        assertNull(stepUps.waitingCustomTab());
    }

    @Test public void onlyCurrentAuthTabResultCanCancelAndLinksCannotSettleIt() {
        BrowserStepUp.Request current = stepUps.start(FIRST, true, first::add);
        stepUps.onLink(code(FIRST));
        assertTrue(first.isEmpty());

        stepUps.onTabClosed(current, code(SECOND));
        stepUps.onTabClosed(current, null);
        assertEquals(Collections.singletonList(null), first);
    }

    @Test public void failedLaunchLeavesNoRequestToComplete() {
        BrowserStepUp.Request failed = stepUps.start(FIRST, true, first::add);
        stepUps.abandon(failed);
        BrowserStepUp.Request next = stepUps.start(SECOND, true, second::add);
        stepUps.onTabClosed(failed, code(FIRST));
        stepUps.cancel();
        stepUps.onTabClosed(next, null);
        assertTrue(first.isEmpty());
        assertEquals(Collections.singletonList(null), second);
    }
}
