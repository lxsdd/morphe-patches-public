/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.io.Closeable;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Absolute deadline for one connect/handshake or wire write. Never retries an operation. */
final class CastIoDeadline {
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, action -> {
        Thread thread = new Thread(action, "Morphe cast I/O deadline");
        thread.setDaemon(true);
        return thread;
    });

    static {
        TIMER.setRemoveOnCancelPolicy(true);
        TIMER.setKeepAliveTime(30, TimeUnit.SECONDS);
        TIMER.allowCoreThreadTimeOut(true);
    }

    interface Operation<T> {
        T run() throws IOException;
    }

    private static final class State {
        boolean finished;
        boolean expired;
    }

    private CastIoDeadline() { }

    static <T> T run(Closeable transport, long timeoutMillis, Operation<T> operation) throws IOException {
        if (timeoutMillis <= 0) throw new IllegalArgumentException("Invalid I/O timeout");
        long start = System.nanoTime();
        long budget = TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        State state = new State();
        var timer = TIMER.schedule(() -> {
            synchronized (state) {
                if (state.finished) return;
                state.expired = true;
            }
            abort(transport);
        }, timeoutMillis, TimeUnit.MILLISECONDS);
        T result;
        try {
            result = operation.run();
        } finally {
            synchronized (state) {
                state.finished = true;
                if (System.nanoTime() - start >= budget) state.expired = true;
            }
            timer.cancel(false);
            if (state.expired) abort(transport);
        }
        if (state.expired) throw new SocketTimeoutException("Cast I/O deadline elapsed");
        return result;
    }

    static void abort(Closeable transport) {
        try {
            transport.close();
        } catch (IOException ignored) { }
    }
}
