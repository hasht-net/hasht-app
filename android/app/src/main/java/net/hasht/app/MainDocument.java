package net.hasht.app;

final class MainDocument {
    final String launchOrigin;
    private String topLevelUrl;
    private long generation;

    MainDocument(String launchOrigin) {
        this.launchOrigin = launchOrigin;
        topLevelUrl = launchOrigin;
    }

    void navigatingTo(String url) {
        topLevelUrl = url;
        generation++;
    }

    long generation() { return generation; }

    boolean allowsAccountSetup(String currentUrl) {
        return PluginCallGate.allowsDocument(launchOrigin, topLevelUrl)
            && (currentUrl == null || PluginCallGate.allowsDocument(launchOrigin, currentUrl));
    }

    boolean matches(long expectedGeneration, String currentUrl) {
        return generation == expectedGeneration && currentUrl != null && allowsAccountSetup(currentUrl);
    }
}
