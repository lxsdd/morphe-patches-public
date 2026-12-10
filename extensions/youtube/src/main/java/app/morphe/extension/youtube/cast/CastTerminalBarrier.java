/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Process-wide predecessor retirement gate. A timeout is not remote completion.
 * The old connection must be closed before its terminal ticket is finished.
 */
final class CastTerminalBarrier<T> {
    static final class Ticket<T> {
        final T previous;
        private final CountDownLatch finished = new CountDownLatch(1);
        private boolean confirmed;

        private Ticket(T previous) { this.previous = previous; }

        private synchronized void finish(boolean result) {
            if (finished.getCount() == 0) return;
            confirmed = result;
            finished.countDown();
        }
    }

    @FunctionalInterface
    interface Proof<T> {
        boolean confirm(T previous) throws InterruptedException;
    }

    private final AtomicReference<Ticket<T>> pending = new AtomicReference<>();

    Ticket<T> begin(T previous) {
        Ticket<T> ticket = new Ticket<>(previous);
        return pending.compareAndSet(null, ticket) ? ticket : null;
    }

    void finish(Ticket<T> ticket, boolean confirmed) {
        ticket.finish(confirmed);
    }

    boolean await(long timeout, TimeUnit unit, Proof<T> proof) throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        Ticket<T> ticket = pending.get();
        if (ticket == null) return true;
        if (!ticket.finished.await(timeout, unit)) return false;
        // CountDownLatch publishes the result. Uncertain completion requires fresh
        // read-only evidence; never authorize another STOP or release by elapsed time.
        if (!ticket.confirmed && !proof.confirm(ticket.previous)) return false;
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        // A stale successful probe cannot release a different retirement.
        return pending.compareAndSet(ticket, null) || pending.get() == null;
    }
}
