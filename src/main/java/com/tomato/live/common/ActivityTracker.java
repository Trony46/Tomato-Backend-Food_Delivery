package com.tomato.live.common;

import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks recent order/rider activity so background workers poll aggressively during traffic
 * (250ms dispatch loop, 5s offline reaper) and go COMPLETELY SILENT when idle.
 * This lets Neon Postgres scale to zero (saving the 100 CU-hr/mo free cap) and keeps
 * Upstash Redis idle command burn at ZERO between submission and evaluation!
 */
@Component
public class ActivityTracker {
    private static final long ACTIVE_WINDOW_MS = 180_000L; // Stay active 3 min after last event

    private final AtomicLong lastActivityMs = new AtomicLong(System.currentTimeMillis());
    private final AtomicBoolean hasPendingWork = new AtomicBoolean(true); // True at boot for recovery sweep

    public void touch() {
        lastActivityMs.set(System.currentTimeMillis());
        hasPendingWork.set(true);
    }

    public void markQuietIfIdle() {
        hasPendingWork.set(false);
    }

    public boolean shouldPollDispatch() {
        return hasPendingWork.get() || (System.currentTimeMillis() - lastActivityMs.get()) < ACTIVE_WINDOW_MS;
    }

    public boolean shouldRunReaper() {
        return (System.currentTimeMillis() - lastActivityMs.get()) < ACTIVE_WINDOW_MS;
    }
}
