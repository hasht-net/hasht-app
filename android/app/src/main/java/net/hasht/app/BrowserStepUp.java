package net.hasht.app;

import java.util.function.Consumer;

/** The request waiting for a step-up result, on the UI thread. */
final class BrowserStepUp {
    static final class Request {
        private final String state;
        private final boolean viaAuthTab;
        private final Consumer<String> complete;

        Request(String state, boolean viaAuthTab, Consumer<String> complete) {
            this.state = state;
            this.viaAuthTab = viaAuthTab;
            this.complete = complete;
        }

        private boolean matches(DeepLinks.StepUpCallback callback) {
            return callback != null && state.equals(callback.state);
        }
    }

    private Request current;

    Request start(String state, boolean viaAuthTab, Consumer<String> complete) {
        cancel();
        current = new Request(state, viaAuthTab, complete);
        return current;
    }

    Request waitingCustomTab() {
        return current != null && !current.viaAuthTab ? current : null;
    }

    void onLink(DeepLinks.StepUpCallback callback) {
        Request request = waitingCustomTab();
        if (request != null && request.matches(callback)) {
            finish(request, callback.code);
        }
    }

    void onTabClosed(Request request, DeepLinks.StepUpCallback callback) {
        finish(request, request.viaAuthTab && request.matches(callback) ? callback.code : null);
    }

    void abandon(Request request) {
        if (current == request) current = null;
    }

    void cancel() {
        if (current != null) finish(current, null);
    }

    private void finish(Request request, String code) {
        if (current != request) return;
        current = null;
        request.complete.accept(code);
    }
}
