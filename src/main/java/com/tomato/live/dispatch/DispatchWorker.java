package com.tomato.live.dispatch;

import com.tomato.live.common.ActivityTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.UUID;

/**
 * Async background worker driven by the PostgreSQL dispatch_jobs outbox table.
 * Processes up to 25 jobs per 250ms tick during traffic, and sleeps silently
 * when idle (saving Neon CU-hours and Upstash Redis commands).
 */
@Component
public class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private static final int MAX_JOBS_PER_TICK = 25;

    private final String workerId = "worker-" + UUID.randomUUID().toString().substring(0, 8);
    private final DispatchService dispatchService;
    private final ActivityTracker activityTracker;

    public DispatchWorker(DispatchService dispatchService, ActivityTracker activityTracker) {
        this.dispatchService = dispatchService;
        this.activityTracker = activityTracker;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onStartupRecovery() {
        try {
            int reclaimed = dispatchService.reclaimStuckJobs();
            int expired = dispatchService.sweepExpiredOffers();
            if (reclaimed > 0 || expired > 0) {
                log.info("Startup recovery: reclaimed {} stuck jobs, expired {} offers", reclaimed, expired);
            }
            activityTracker.touch();
        } catch (Exception ex) {
            log.warn("Startup recovery skipped: {}", ex.getMessage());
        }
    }

    @Scheduled(fixedDelay = 250L)
    public void pollDispatchQueue() {
        if (!activityTracker.shouldPollDispatch()) {
            return;
        }
        int processed = 0;
        for (int i = 0; i < MAX_JOBS_PER_TICK; i++) {
            Optional<DispatchService.ClaimedJob> job = dispatchService.claimNextDueJob(workerId);
            if (job.isEmpty()) {
                break;
            }
            dispatchService.processJob(job.get());
            processed++;
        }
        if (processed == 0) {
            activityTracker.markQuietIfIdle();
        }
    }

    @Scheduled(fixedDelay = 5_000L)
    public void sweepTimeoutsAndStuckJobs() {
        if (!activityTracker.shouldPollDispatch()) {
            return;
        }
        try {
            dispatchService.reclaimStuckJobs();
            dispatchService.sweepExpiredOffers();
        } catch (Exception ex) {
            log.debug("Timeout sweep skipped: {}", ex.getMessage());
        }
    }
}
