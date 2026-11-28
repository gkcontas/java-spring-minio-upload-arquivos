package com.gkcontas.files.api;

import com.gkcontas.files.domain.NotFoundException;
import com.gkcontas.files.maintenance.MaintenanceJobs;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** Runs a scheduled job on demand. Would sit behind an admin role in a real deployment. */
@RestController
@RequiredArgsConstructor
class MaintenanceController {

    private final MaintenanceJobs jobs;

    @PostMapping("/maintenance/{job}")
    Object run(@PathVariable String job) {
        return switch (job) {
            case "reconcile-pending" -> jobs.reconcilePending();
            case "purge" -> jobs.purge();
            case "sweep-orphans" -> jobs.sweepOrphans();
            case "abort-stale-multipart" -> jobs.abortStaleMultipartUploads();
            default -> throw new NotFoundException("unknown job: " + job);
        };
    }
}
