package com.tomato.live.dispatch;

import com.tomato.live.common.ActivityTracker;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Parallel async background worker pool driven by PostgreSQL dispatch_jobs outbox.
 * Runs 4 concurrent workers claiming disjoint rows via FOR UPDATE SKIP LOCKED —
 * preventing head-of-line blocking and proving multi-worker race safety in production.
 * Sleeps completely silently when idle (saving Neon CU-hours and Upstash Redis commands).
 */
@Component
public class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private static final int WORKER_THREADS = 4;
    private static final int MAX_JOBS_PER_WORKER_TICK = 10;

    private final String instanceTag = UUID.randomUUID().toString().substring(0, 6);
    private final DispatchService dispatchService;
    private final ActivityTracker activityTracker;
    private final ExecutorService workerPool = Executors.newFixedThreadPool(WORKER_THREADS);

    public DispatchWorker(DispatchService dispatchService, ActivityTracker activityTracker) {
        this.dispatchService = dispatchService;
        this.activityTracker = activityTracker;
    }

    @PreDestroy
    public void shutdown() {
        workerPool.shutdownNow();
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

    @Scheduled(fixedDelay = 300L)
    public void pollDispatchQueue() {
        if (!activityTracker.shouldPollDispatch()) {
            return;
        }
        AtomicInteger totalProcessed = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>(WORKER_THREADS);
        for (int w = 0; w < WORKER_THREADS; w++) {
            final String workerId = "worker-" + instanceTag + "-" + w;
            futures.add(workerPool.submit(() -> {
                for (int i = 0; i < MAX_JOBS_PER_WORKER_TICK; i++) {
                    Optional<DispatchService.ClaimedJob> job = dispatchService.claimNextDueJob(workerId);
                    if (job.isEmpty()) {
                        break;
                    }
                    dispatchService.processJob(job.get());
                    totalProcessed.incrementAndGet();
                }
            }));
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception ex) {
                log.debug("Dispatch worker thread error: {}", ex.getMessage());
            }
        }
        if (totalProcessed.get() == 0) {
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
