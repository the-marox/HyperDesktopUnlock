/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.job.JobParameters;
import android.app.job.JobService;

/** Controllo aggiornamenti periodico (solo se l'utente ha attivato la notifica). */
public class UpdateJobService extends JobService {

    @Override public boolean onStartJob(final JobParameters params) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    UpdateChecker.notifyIfNew(UpdateJobService.this, UpdateChecker.fetch(UpdateJobService.this));
                } catch (Throwable ignored) {
                } finally {
                    jobFinished(params, false);
                }
            }
        }, "HyperDesktop-updatejob").start();
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) { return false; }
}
