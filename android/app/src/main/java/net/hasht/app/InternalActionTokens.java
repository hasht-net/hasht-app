package net.hasht.app;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

final class InternalActionTokens<T> {
    private static final long LIFETIME_MS = 60_000;
    private static final int MAX_PENDING = 16;
    private final Map<String, Action<T>> pending = new LinkedHashMap<>();

    synchronized String issue(String action, T payload, long now) {
        for (Iterator<Action<T>> it = pending.values().iterator(); it.hasNext();) {
            if (it.next().expiresAt <= now) it.remove();
        }
        if (pending.size() >= MAX_PENDING) pending.remove(pending.keySet().iterator().next());
        String token = UUID.randomUUID().toString();
        pending.put(token, new Action<>(action, payload, now + LIFETIME_MS));
        return token;
    }

    synchronized T consume(String action, String token, long now) {
        Action<T> entry = pending.get(token);
        if (entry == null || !entry.action.equals(action)) return null;
        pending.remove(token);
        return now < entry.expiresAt ? entry.payload : null;
    }

    private static final class Action<T> {
        final String action;
        final T payload;
        final long expiresAt;

        Action(String action, T payload, long expiresAt) {
            this.action = action;
            this.payload = payload;
            this.expiresAt = expiresAt;
        }
    }
}
