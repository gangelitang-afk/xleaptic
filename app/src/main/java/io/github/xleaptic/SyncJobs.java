package io.github.xleaptic;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.os.PersistableBundle;
import android.util.Log;

import java.util.concurrent.TimeUnit;

final class SyncJobs {
    static final int CAPTURE = 120, HEALTH = 121, INTERVALS = 122, FEISHU = 123;
    static final String RING = "ring";
    private static final String TAG = "xleaptic.sync";

    static synchronized void reconcile(Context context, SyncSettings settings) {
        String ring = settings.ring();
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (settings.collects(ring)) schedule(context, scheduler, settings, ring, CAPTURE, 0);
        else scheduler.cancel(CAPTURE);
        if (!matches(scheduler.getPendingJob(HEALTH), ring) || !settings.enabled(ring, RingStore.HEALTH))
            scheduler.cancel(HEALTH);
        if (!matches(scheduler.getPendingJob(INTERVALS), ring) || !settings.enabled(ring, RingStore.INTERVALS))
            scheduler.cancel(INTERVALS);
        if (!matches(scheduler.getPendingJob(FEISHU), ring) || !settings.enabled(ring, RingStore.FEISHU))
            scheduler.cancel(FEISHU);
    }

    static synchronized void requestExports(Context context, SyncSettings settings, String ring) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (settings.enabled(ring, RingStore.HEALTH)) schedule(context, scheduler, settings, ring, HEALTH, RingStore.HEALTH);
        if (settings.enabled(ring, RingStore.INTERVALS) && !settings.rejectedKey(ring)) schedule(context, scheduler, settings, ring, INTERVALS, RingStore.INTERVALS);
        if (settings.enabled(ring, RingStore.FEISHU) && !settings.feishuRejected(ring)) schedule(context, scheduler, settings, ring, FEISHU, RingStore.FEISHU);
    }

    private static boolean matches(JobInfo pending, String ring) {
        return pending != null && ring.equals(pending.getExtras().getString(RING));
    }

    private static void schedule(Context context, JobScheduler scheduler, SyncSettings settings, String ring,
                                 int id, int target) {
        if (matches(scheduler.getPendingJob(id), ring)) return;
        PersistableBundle extras = new PersistableBundle();
        extras.putString(RING, ring);
        JobInfo.Builder builder = new JobInfo.Builder(id, new ComponentName(context, SyncJob.class))
                .setPersisted(true).setExtras(extras);
        if (id == CAPTURE) builder.setPeriodic(TimeUnit.HOURS.toMillis(1));
        else {
            builder.setMinimumLatency(TimeUnit.SECONDS.toMillis(5))
                    .setBackoffCriteria(TimeUnit.MINUTES.toMillis(15), JobInfo.BACKOFF_POLICY_EXPONENTIAL);
            if (id == INTERVALS || id == FEISHU) builder.setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY);
        }
        try {
            if (scheduler.schedule(builder.build()) == JobScheduler.RESULT_SUCCESS) return;
        } catch (RuntimeException e) {
            Log.w(TAG, "无法安排后台任务 " + id + ": " + e.getClass().getSimpleName());
        }
        settings.status(ring, target, "系统未接受后台任务");
    }
}
