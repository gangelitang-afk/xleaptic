package io.github.xleaptic;

import android.Manifest;
import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.pm.PackageManager;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import io.github.xleaptic.ble.RingClient;
import io.github.xleaptic.protocol.Sample;

public final class SyncJob extends JobService {
    private static final long CAPTURE_TIMEOUT = TimeUnit.SECONDS.toMillis(160);
    private static final long EXPORT_WINDOW = TimeUnit.SECONDS.toMillis(90);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, Run> runs = new HashMap<>();
    private SyncRuntime runtime;

    @Override public boolean onStartJob(JobParameters params) {
        runtime = SyncRuntime.get(this);
        String ring = params.getExtras().getString(SyncJobs.RING, "");
        Run run;
        if (params.getJobId() == SyncJobs.CAPTURE) {
            if (!runtime.settings.collects(ring)) return false;
            SyncJobs.requestExports(this, runtime.settings, ring);
            if (Build.VERSION.SDK_INT >= 31
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                runtime.settings.status(ring, 0, "缺少蓝牙连接权限");
                return false;
            }
            run = new Capture(params, ring);
        } else {
            int target = params.getJobId() == SyncJobs.HEALTH ? RingStore.HEALTH
                    : params.getJobId() == SyncJobs.FEISHU ? RingStore.FEISHU : RingStore.INTERVALS;
            if (!runtime.settings.enabled(ring, target)) return false;
            run = new Delivery(params, ring, target);
        }
        runs.put(params.getJobId(), run);
        main.post(run::start);
        return true;
    }

    @Override public boolean onStopJob(JobParameters params) {
        Run run = runs.remove(params.getJobId());
        if (run == null) return false;
        run.stop();
        return run instanceof Delivery && ((Delivery) run).enabled();
    }

    @Override public void onDestroy() {
        for (Run run : runs.values()) run.stop();
        runs.clear();
        super.onDestroy();
    }

    private abstract class Run {
        final JobParameters params;
        final String ring;
        volatile boolean stopped;

        Run(JobParameters params, String ring) {
            this.params = params;
            this.ring = ring;
        }

        abstract void start();

        void stop() { stopped = true; }

        void finish(boolean retry) {
            main.post(() -> {
                if (runs.remove(params.getJobId(), this)) jobFinished(params, retry);
            });
        }
    }

    private final class Capture extends Run implements RingClient.Listener {
        private final Runnable timeout = () -> end("后台采集超时");
        private final Runnable preempt = () -> end("已让出连接给前台");
        private RingClient client;
        private boolean reading, completed, usingGestureConnection;
        private String stopping;
        private ZoneId zone = ZoneId.systemDefault();

        Capture(JobParameters params, String ring) { super(params, ring); }

        @Override void start() {
            if (stopped || completed) return;
            if (!runtime.settings.collects(ring)) {
                end("后台采集已关闭");
                return;
            }
            if (RingHandoff.isPaused(SyncJob.this, ring)) {
                end(RingHandoff.PAUSED_MESSAGE);
                return;
            }
            RingSession session = RingSession.get(SyncJob.this);
            usingGestureConnection = session.canReuseForBackground(ring);
            if (!usingGestureConnection && !BleSession.claimBackground(preempt)) {
                completed = true;
                runtime.settings.status(ring, 0, "正在使用戒指，将在以后重试");
                finish(false);
                return;
            }
            main.postDelayed(timeout, CAPTURE_TIMEOUT);
            if (usingGestureConnection) {
                session.syncForBackground(daysToRead(), this::canContinue, this);
                return;
            }
            try {
                client = new RingClient(getApplicationContext(), this);
                client.connectInBackground(SyncJob.this, ring);
            } catch (RuntimeException e) {
                end("无法连接戒指（" + e.getClass().getSimpleName() + "）");
            }
        }

        @Override public void onState(RingClient.State state, String detail) {
            if (completed) return;
            if (state == RingClient.State.READY && !reading) {
                if (!runtime.settings.collects(ring)) {
                    end("后台采集已关闭");
                    return;
                }
                client.sync(daysToRead(), this::canContinue);
            } else if (state == RingClient.State.IDLE && !reading) {
                // When reading, the partial onSyncResult follows IDLE synchronously.
                complete(Collections.emptyList(), false, detail);
            }
        }

        private int daysToRead() {
            reading = true;
            zone = ZoneId.systemDefault();
            LocalDate today = LocalDate.now(zone);
            long last = runtime.settings.lastComplete(ring);
            return last == 0 ? 2 : (int) Math.min(7, Math.max(2, 1 + ChronoUnit.DAYS.between(
                    Instant.ofEpochMilli(last).atZone(zone).toLocalDate(), today)));
        }

        private boolean canContinue() {
            return !stopped && stopping == null && runtime.settings.collects(ring);
        }

        @Override public void onDevice(RingClient.Discovery device) {}
        @Override public void onBattery(int percent) {}

        @Override public void onSyncResult(List<Sample> samples, boolean complete, String detail) {
            complete(samples, complete, detail);
        }

        @Override void stop() {
            super.stop();
            end("系统停止了后台采集");
        }

        private void end(String reason) {
            if (completed || stopping != null) return;
            stopping = reason;
            if (usingGestureConnection) return; // Let the in-flight request finish before stopping the shared batch.
            if (client != null) client.close();
            if (!completed) complete(Collections.emptyList(), false, reason);
        }

        private void complete(List<Sample> samples, boolean success, String detail) {
            if (completed) return;
            completed = true;
            main.removeCallbacks(timeout);
            if (client != null) client.close();
            BleSession.releaseBackground(preempt);
            String outcome = stopping == null ? detail : stopping;
            runtime.storage.execute(() -> {
                try {
                    if (success || !samples.isEmpty()) runtime.save(SyncJob.this, ring, samples, zone, success);
                    if (success) runtime.settings.markCaptureComplete(ring);
                    runtime.settings.status(ring, 0, outcome + " · 已保存 " + samples.size() + " 条");
                } catch (RuntimeException e) {
                    runtime.settings.status(ring, 0, "无法保存采集数据（" + e.getClass().getSimpleName() + "）");
                }
                finish(false);
            });
        }
    }

    private final class Delivery extends Run {
        private final int target;
        private Future<?> task;

        Delivery(JobParameters params, String ring, int target) {
            super(params, ring);
            this.target = target;
        }

        boolean enabled() { return runtime.settings.enabled(ring, target); }
        private boolean allowed() { return !stopped && enabled(); }

        @Override void start() {
            if (!allowed()) {
                finish(false);
                return;
            }
            task = (target == RingStore.HEALTH ? runtime.health : runtime.network).submit(() -> {
                boolean retry = false;
                try {
                    if (allowed()) retry = target == RingStore.HEALTH ? deliverHealth()
                            : target == RingStore.FEISHU ? deliverFeishu() : deliverIntervals();
                } catch (RuntimeException e) {
                    status("后台导出失败（" + e.getClass().getSimpleName() + "）");
                    retry = true;
                }
                finish(retry && allowed());
            });
        }

        @Override void stop() {
            super.stop();
            if (task != null) task.cancel(true);
        }

        private void status(String message) {
            if (allowed()) runtime.settings.status(ring, target, message);
        }

        private boolean deliverHealth() {
            if (Build.VERSION.SDK_INT < 34 || !HealthExport.available(SyncJob.this)) {
                status("此设备未提供 Health Connect");
                return false;
            }
            return writeHealthDays();
        }

        private boolean writeHealthDays() {
            boolean anyGranted = false;
            for (String permission : HealthExport.permissions(null))
                if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) anyGranted = true;
            if (!anyGranted) {
                status("请在后台同步设置中授予 Health Connect 写入权限");
                return false;
            }
            int done = 0;
            String blocked = null;
            String after = "";
            long end = SystemClock.elapsedRealtime() + EXPORT_WINDOW;
            while (allowed()) {
                List<RingStore.Pending> page = runtime.db.pending(ring, target, after, 20);
                if (page.isEmpty()) break;
                for (RingStore.Pending pending : page) {
                    if (!allowed()) return false;
                    if (SystemClock.elapsedRealtime() >= end) return true;
                    after = pending.day.toString();
                    DayLog day = runtime.db.read(ring, pending.day);
                    HealthExport.Result result = HealthExport.write(SyncJob.this, ring, day,
                            runtime.db.nextHealthVersion(), pending.written, this::allowed);
                    switch (result.state) {
                        case DONE:
                            runtime.db.acknowledge(pending);
                            done++;
                            break;
                        case PARTIAL:
                            runtime.db.recordWritten(pending, result.written);
                            blocked = result.message;
                            break;
                        case RETRY:
                            status(result.message);
                            return true;
                        case STOPPED:
                            return false;
                        default:
                            blocked = result.message;
                    }
                }
            }
            if (blocked != null) status((done == 0 ? "" : "已处理 " + done + " 天；") + blocked);
            else if (done > 0) status("已处理 " + done + " 天的 Health Connect 记录");
            return false;
        }

        private boolean deliverIntervals() {
            String token = runtime.settings.keyToken(ring);
            if (token == null || runtime.settings.rejectedKey(ring)) {
                status("请在后台同步设置中填写有效的 Intervals.icu API key");
                return false;
            }
            String key;
            try {
                key = runtime.settings.apiKey(ring);
            } catch (GeneralSecurityException e) {
                status("无法读取保存的 API key，请重新填写");
                return false;
            }
            Network network = Build.VERSION.SDK_INT >= 28 ? params.getNetwork() : null;
            String after = "";
            int done = 0;
            String rejected = null;
            long end = SystemClock.elapsedRealtime() + EXPORT_WINDOW;
            while (allowed() && token.equals(runtime.settings.keyToken(ring))) {
                List<RingStore.Pending> page = runtime.db.pending(ring, target, after, 20);
                if (page.isEmpty()) break;
                for (RingStore.Pending pending : page) {
                    if (!allowed() || !token.equals(runtime.settings.keyToken(ring))) return false;
                    if (SystemClock.elapsedRealtime() >= end) return true;
                    after = pending.day.toString();
                    try {
                        JSONObject values = runtime.db.wellness(ring, pending.day);
                        if (values.length() > 0) {
                            if (!allowed() || !token.equals(runtime.settings.keyToken(ring))) return false;
                            Intervals.upload(values, key, network);
                            done++;
                        }
                        if (!allowed() || !token.equals(runtime.settings.keyToken(ring))) return false;
                        runtime.db.acknowledge(pending);
                    } catch (Intervals.HttpStatusException e) {
                        if (!token.equals(runtime.settings.keyToken(ring))) return false;
                        if (e.status == 401 || e.status == 403) {
                            runtime.settings.rejectKey(ring, token);
                            status("Intervals.icu 拒绝 API key（HTTP " + e.status + "），请重新填写");
                            return false;
                        }
                        String error = "Intervals.icu 返回 HTTP " + e.status;
                        if (e.status == 408 || e.status == 429 || e.status >= 500) {
                            status(error + "，记录等待重试");
                            return true;
                        }
                        rejected = pending.day + " · " + error;
                    } catch (IOException e) {
                        status("无法连接 Intervals.icu，记录等待重试");
                        return true;
                    } catch (JSONException e) {
                        rejected = pending.day + " · 无法生成日汇总";
                    }
                }
            }
            if (rejected != null) status(rejected + "，保留待发送记录");
            else if (done > 0) status("已上传 " + done + " 天的 Intervals.icu 汇总");
            return false;
        }

        private boolean deliverFeishu() {
            String token = runtime.settings.feishuToken(ring);
            if (token == null || runtime.settings.feishuRejected(ring)) {
                status("请在后台同步设置中粘贴飞书同步配置 JSON");
                return false;
            }
            FeishuSync.Config config;
            try {
                config = runtime.settings.feishuConfig(ring);
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                status("无法读取已保存的飞书配置，请重新填写");
                return false;
            }
            Network network = Build.VERSION.SDK_INT >= 28 ? params.getNetwork() : null;
            String after = "";
            int done = 0;
            int cards = 0;
            String rejected = null;
            long end = SystemClock.elapsedRealtime() + EXPORT_WINDOW;
            LocalDate today = LocalDate.now();
            while (allowed() && token.equals(runtime.settings.feishuToken(ring))) {
                List<RingStore.Pending> page = runtime.db.pending(ring, target, after, 20);
                if (page.isEmpty()) break;
                for (RingStore.Pending pending : page) {
                    if (!allowed() || !token.equals(runtime.settings.feishuToken(ring))) return false;
                    if (SystemClock.elapsedRealtime() >= end) return true;
                    after = pending.day.toString();
                    try {
                        JSONObject summary = runtime.db.feishuSummary(ring, pending.day);
                        if (FeishuSync.hasUsefulMetrics(summary)) {
                            boolean sendCard = config.dailyCard
                                    && pending.day.equals(today)
                                    && summary.optLong("sleepSecs", 0L) > 0L
                                    && !pending.day.toString().equals(runtime.settings.lastSleepCardDay(ring));
                            if (!allowed() || !token.equals(runtime.settings.feishuToken(ring))) return false;
                            FeishuSync.syncDay(summary, config, sendCard, network);
                            if (sendCard) {
                                runtime.settings.markSleepCardSent(ring, pending.day.toString());
                                cards++;
                            }
                            done++;
                        }
                        if (!allowed() || !token.equals(runtime.settings.feishuToken(ring))) return false;
                        runtime.db.acknowledge(pending);
                    } catch (FeishuSync.ApiException e) {
                        if (!token.equals(runtime.settings.feishuToken(ring))) return false;
                        if (e.isAuthError()) {
                            runtime.settings.rejectFeishu(ring, token);
                            status("飞书认证失败，请重新填写配置");
                            return false;
                        }
                        if (e.isRetryable()) {
                            status(e.getMessage() + "，记录等待重试");
                            return true;
                        }
                        rejected = pending.day + " · " + e.getMessage();
                    } catch (IOException e) {
                        status("无法连接飞书接口，记录等待重试");
                        return true;
                    } catch (JSONException e) {
                        rejected = pending.day + " · 无法生成飞书汇总";
                    }
                }
            }
            if (rejected != null) status(rejected + "，保留待发送记录");
            else if (done > 0) status("已同步 " + done + " 天至飞书" + (cards > 0 ? "（已发晨间睡眠卡）" : ""));
            return false;
        }
    }
}
