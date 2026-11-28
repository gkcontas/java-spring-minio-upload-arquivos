package com.gkcontas.files.maintenance;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Off in tests: they trigger the jobs by hand and assert on the state they
 * created, instead of racing a timer. With more than one instance these need
 * a lock (ShedLock or similar); every job is idempotent, so a double run
 * costs work, not correctness.
 */
@Configuration
@EnableScheduling
@RequiredArgsConstructor
@ConditionalOnProperty(name = "files.maintenance.scheduled", havingValue = "true")
class MaintenanceScheduler {

    private final MaintenanceJobs jobs;

    @Scheduled(fixedDelayString = "${files.maintenance.reconcile-every:PT5M}")
    void reconcile() {
        jobs.reconcilePending();
    }

    @Scheduled(cron = "${files.maintenance.purge-cron:0 30 3 * * *}")
    void purge() {
        jobs.purge();
    }

    @Scheduled(cron = "${files.maintenance.sweep-cron:0 0 4 * * *}")
    void sweepAndAbort() {
        jobs.sweepOrphans();
        jobs.abortStaleMultipartUploads();
    }
}
