/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.Executor;

/**
 * One serialized dispatch path. Adjacent replaceable intents share a small ordered mailbox.
 * Structural commands, queries and terminal events seal the mailbox: no reordering across them.
 * This bounds repetitive bursts, not an arbitrary sequence of nonreplaceable events.
 * Never call app code or acquire a service lifecycle lock while holding this monitor.
 */
final class CastLoungeDispatch {
    private static final class Batch {
        final Object owner;
        final String family;
        final LinkedHashMap<String, Runnable> tasks = new LinkedHashMap<>();

        Batch(Object owner, String family) {
            this.owner = owner;
            this.family = family;
        }

        boolean matches(Object owner, String family) {
            return this.owner == owner && this.family != null && this.family.equals(family);
        }

        void put(String kind, Runnable task) {
            tasks.remove(kind);
            tasks.put(kind, task);
        }

        Runnable poll() {
            var entries = tasks.entrySet().iterator();
            Runnable task = entries.next().getValue();
            entries.remove();
            return task;
        }
    }

    private final Executor executor;
    private final Runnable failure;
    private final ArrayDeque<Batch> queue = new ArrayDeque<>();
    private boolean scheduled;

    CastLoungeDispatch(Executor executor, Runnable failure) {
        this.executor = Objects.requireNonNull(executor);
        this.failure = Objects.requireNonNull(failure);
    }

    void barrier(Runnable task) {
        enqueue(null, null, "", task);
    }

    void latest(Object owner, String family, String kind, Runnable task) {
        enqueue(Objects.requireNonNull(owner), Objects.requireNonNull(family),
                Objects.requireNonNull(kind), task);
    }

    private void enqueue(Object owner, String family, String kind, Runnable task) {
        Objects.requireNonNull(task);
        synchronized (this) {
            Batch tail = queue.peekLast();
            if (family == null || tail == null || !tail.matches(owner, family)) {
                tail = new Batch(owner, family);
                queue.addLast(tail);
            }
            tail.put(kind, task);
            if (scheduled) return;
            scheduled = true;
        }
        try {
            executor.execute(this::drain);
        } catch (RuntimeException ex) {
            // The production executor is process-lifetime. If it cannot schedule,
            // do not replay retained events on a later submission.
            synchronized (this) {
                queue.clear();
                scheduled = false;
            }
            failure.run();
        }
    }

    private void drain() {
        while (true) {
            Runnable task;
            synchronized (this) {
                Batch head = queue.peekFirst();
                if (head == null) {
                    scheduled = false;
                    return;
                }
                task = head.poll();
                if (head.tasks.isEmpty()) queue.removeFirst();
            }
            try {
                task.run();
            } catch (RuntimeException ex) {
                failure.run();
            }
        }
    }
}
