/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import static org.junit.Assert.*;

public class CastLoungeDispatchTest {
    private static final class ManualExecutor implements Executor {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        @Override public void execute(Runnable task) { tasks.add(task); }
        void run() { while (!tasks.isEmpty()) tasks.removeFirst().run(); }
    }

    @Test public void burstRetainsOnlyLatestControlValuesInSurvivingOrder() {
        var executor = new ManualExecutor();
        var output = new ArrayList<String>();
        var dispatch = new CastLoungeDispatch(executor, () -> fail("dispatch failed"));
        Object binding = new Object();
        for (int i = 0; i < 10000; i++) {
            int value = i;
            dispatch.latest(binding, "control", "seek", () -> output.add("seek-" + value));
            dispatch.latest(binding, "control", "volume", () -> output.add("volume-" + value));
            dispatch.latest(binding, "control", "playback", () -> output.add("play-" + value));
        }
        assertEquals(1, executor.tasks.size());
        assertTrue(output.isEmpty());
        executor.run();
        assertEquals(List.of("seek-9999", "volume-9999", "play-9999"), output);
    }

    @Test public void structuralEventsSealReplaceableIntents() {
        var executor = new ManualExecutor();
        var output = new ArrayList<String>();
        var dispatch = new CastLoungeDispatch(executor, () -> fail("dispatch failed"));
        Object binding = new Object();
        dispatch.latest(binding, "control", "seek", () -> output.add("before"));
        dispatch.barrier(() -> output.add("next-video"));
        dispatch.latest(binding, "control", "seek", () -> output.add("after"));
        dispatch.barrier(() -> output.add("query"));
        dispatch.latest(binding, "control", "seek", () -> output.add("after-query"));
        dispatch.barrier(() -> output.add("stop"));
        executor.run();
        assertEquals(List.of("before", "next-video", "after", "query", "after-query", "stop"), output);
    }

    @Test public void stateTransitionsTerminalEventsAndBindingChangesAreNotCollapsed() {
        var executor = new ManualExecutor();
        var output = new ArrayList<String>();
        var dispatch = new CastLoungeDispatch(executor, () -> fail("dispatch failed"));
        Object a = new Object(), b = new Object();
        dispatch.latest(a, "media:a:PLAYING", "snapshot", () -> output.add("old"));
        dispatch.latest(a, "media:a:PLAYING", "snapshot", () -> output.add("playing"));
        dispatch.latest(a, "media:a:PAUSED", "snapshot", () -> output.add("paused"));
        dispatch.latest(a, "media:a:PLAYING", "snapshot", () -> output.add("resumed"));
        dispatch.barrier(() -> output.add("ended"));
        dispatch.latest(a, "media:b:PLAYING", "snapshot", () -> output.add("next-generation"));
        dispatch.latest(b, "media:b:PLAYING", "snapshot", () -> output.add("new-binding"));
        executor.run();
        assertEquals(List.of("playing", "paused", "resumed", "ended", "next-generation", "new-binding"), output);
    }

    @Test public void reentrantSubmissionAndTaskFailureDoNotStrandTheDrain() {
        var executor = new ManualExecutor();
        var output = new ArrayList<String>();
        var dispatch = new CastLoungeDispatch(executor, () -> output.add("failure"));
        dispatch.barrier(() -> {
            assertFalse(Thread.holdsLock(dispatch));
            dispatch.barrier(() -> output.add("reentrant"));
            throw new IllegalStateException("synthetic");
        });
        dispatch.barrier(() -> output.add("existing"));
        executor.run();
        assertEquals(List.of("failure", "existing", "reentrant"), output);
        dispatch.barrier(() -> output.add("new-drain"));
        assertEquals(1, executor.tasks.size());
        executor.run();
        assertEquals(List.of("failure", "existing", "reentrant", "new-drain"), output);
    }

    @Test public void schedulingFailureCannotReplayRejectedWork() {
        var executor = new ManualExecutor();
        var output = new ArrayList<String>();
        boolean[] reject = {true};
        var dispatch = new CastLoungeDispatch(task -> {
            if (reject[0]) throw new java.util.concurrent.RejectedExecutionException();
            executor.execute(task);
        }, () -> output.add("failure"));
        dispatch.barrier(() -> output.add("rejected"));
        reject[0] = false;
        dispatch.barrier(() -> output.add("accepted"));
        executor.run();
        assertEquals(List.of("failure", "accepted"), output);
    }
}
