package io.github.xin0aini.pixelimsnext;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

import org.json.JSONObject;

import java.util.Iterator;

/**
 * Persisted periodic backstop for carrier-override observation: runs even
 * if the foreground service was killed, judges expiry, retries pending
 * rollbacks, and restarts the watch service while observation continues.
 * No extra dependency (WorkManager would add size); JobScheduler periodic
 * minimum is 15 minutes, which is plenty for a 24 h window.
 */
public class CarrierWatchJobService extends JobService {

    private static final int JOB_ID = 7102;

    public static void schedule(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js == null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(ctx, CarrierWatchJobService.class))
                    .setPeriodic(15L * 60 * 1000)
                    .setPersisted(true)
                    .build();
            js.schedule(job);
        } catch (Throwable t) {
            CarrierFill.log(ctx, "watch job schedule failed: " + t);
        }
    }

    public static void cancel(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js != null) js.cancel(JOB_ID);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        new Thread(() -> {
            try {
                judge();
            } finally {
                jobFinished(params, false);
            }
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    private void judge() {
        JSONObject all = CarrierFill.loadAll(this);
        Iterator<String> keys = all.keys();
        boolean anyLeft = false;
        while (keys.hasNext()) {
            String key = keys.next();
            JSONObject state = all.optJSONObject(key);
            if (state == null) continue;
            if (state.optBoolean("pendingRollback")
                    || CarrierFill.isObserving(state)) {
                anyLeft = true;
            }
            if (!CarrierFill.isObserving(state)) continue;
            String verdict = CarrierFill.expiryVerdict(this, state);
            if ("verified".equals(verdict)) {
                try {
                    state.put("state", CarrierFill.STATE_VERIFIED);
                    state.put("verdict", "expiry-stable-job");
                } catch (Exception ignored) {
                }
                CarrierFill.save(this, key, state);
                CarrierFill.log(this, "carrier override verified (job) "
                        + state.optString("simName"));
            } else if ("rollback".equals(verdict)
                    || state.optBoolean("pendingRollback")) {
                try {
                    state.put("pendingRollback", true);
                } catch (Exception ignored) {
                }
                CarrierFill.save(this, key, state);
                // FGS performs the actual rollback bind; starting it from a
                // job may be refused, in which case next app open retries.
                CarrierWatchService.startIfNeeded(this);
            }
        }
        if (!anyLeft) cancel(this);
        else CarrierWatchService.startIfNeeded(this);
    }
}
