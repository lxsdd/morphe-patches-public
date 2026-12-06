/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import static org.junit.Assert.*;

public class CastMenuScanTest {
    @Test public void successfulDrainedScanCanExpireUnseenRoutes() {
        CastMenuScan scan = new CastMenuScan();
        scan.started(100);
        scan.resolved();
        assertFalse(scan.canPrune(10099, false));
        assertTrue(scan.canPrune(10100, false));
        assertFalse(scan.canPrune(10100, true));
    }

    @Test public void emptyOrNotStartedScanNeverExpiresRoutes() {
        CastMenuScan scan = new CastMenuScan();
        scan.resolved();
        assertFalse(scan.canPrune(20000, false));
        CastMenuScan empty = new CastMenuScan();
        empty.started(0);
        assertFalse(empty.canPrune(60000, false));
    }

    @Test public void anyIncompleteObservationPreservesMenuUntilNextScan() {
        CastMenuScan scan = new CastMenuScan();
        scan.started(100);
        scan.resolved();
        assertTrue(scan.canPrune(10100, false));
        scan.incomplete();
        scan.resolved();
        scan.started(10100);
        assertFalse(scan.canPrune(100000, false));
        CastMenuScan next = new CastMenuScan();
        next.started(100000);
        next.resolved();
        assertTrue(next.canPrune(110000, false));
    }

    @Test public void elapsedTimeIsMeasuredFromConfirmedStart() {
        CastMenuScan scan = new CastMenuScan();
        scan.started(5000);
        scan.started(7000);
        scan.resolved();
        assertFalse(scan.canPrune(4999, false));
        assertFalse(scan.canPrune(14999, false));
        assertTrue(scan.canPrune(15000, false));
    }
}
