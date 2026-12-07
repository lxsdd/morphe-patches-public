/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bounded, main-thread-only resolve scheduling. Tickets fence delayed callbacks after completion. */
final class CastResolveBatch<K, V> {
    record Ticket<K, V>(K key, V value, long serial) { }
    private final int activeLimit;
    private final int pendingLimit;
    private final Map<K, V> pending = new LinkedHashMap<>();
    private final Map<K, Ticket<K, V>> active = new LinkedHashMap<>();
    private long serial;
    private boolean stopped;

    CastResolveBatch(int activeLimit, int pendingLimit) {
        if (activeLimit < 1 || pendingLimit < 1) throw new IllegalArgumentException("Invalid limits");
        this.activeLimit = activeLimit;
        this.pendingLimit = pendingLimit;
    }

    boolean offer(K key, V value) {
        if (stopped || key == null || value == null || active.containsKey(key)) return false;
        if (!pending.containsKey(key) && pending.size() >= pendingLimit) return false;
        pending.put(key, value);
        return true;
    }

    Ticket<K, V> poll() {
        if (stopped || active.size() >= activeLimit || pending.isEmpty()) return null;
        var iterator = pending.entrySet().iterator();
        var entry = iterator.next();
        var ticket = new Ticket<>(entry.getKey(), entry.getValue(), ++serial);
        iterator.remove();
        active.put(ticket.key(), ticket);
        return ticket;
    }

    boolean active(Ticket<K, V> ticket) {
        return !stopped && active.get(ticket.key()) == ticket;
    }

    boolean finish(Ticket<K, V> ticket) {
        if (!active(ticket)) return false;
        active.remove(ticket.key());
        return true;
    }

    void stop() {
        stopped = true;
        pending.clear();
        active.clear();
    }
}
