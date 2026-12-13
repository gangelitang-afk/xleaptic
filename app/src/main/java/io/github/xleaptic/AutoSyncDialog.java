package io.github.xleaptic;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.security.GeneralSecurityException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

final class AutoSyncDialog {
    static final int HEALTH_PERMISSION = 14;

    static void show(Activity activity, Ui ui, SyncRuntime runtime, String ring, Runnable updated) {
        SyncSettings settings = runtime.settings;
        LinearLayout panel = ui.col();
        ui.pad(panel, 22, 8);
        panel.addView(ui.text("约每小时尝试连接这枚戒指。Android 可能延后执行。首次补拉近两天；启用自动导出时会补送近两天的本机记录。", 15, Ui.INK, false));
        CheckBox local = check(activity, panel, "后台采集并保存到本机", settings.collects(ring));
        boolean healthAvailable = Build.VERSION.SDK_INT >= 34 && HealthExport.available(activity);
        CheckBox health = check(activity, panel, "自动写入 Health Connect", settings.enabled(ring, RingStore.HEALTH));
        panel.addView(ui.text(healthAvailable ? "心率、分段步数、血氧和睡眠。只写入获授权的类型。"
                : "需要提供 Health Connect 的 Android 14 或更高版本。", 13, Ui.MUTED, false));
        CheckBox cloud = check(activity, panel, "自动上传到 Intervals.icu", settings.enabled(ring, RingStore.INTERVALS));
        panel.addView(ui.text("日步数、HRV SDNN、睡眠时长和睡眠心率。自动上传的 API key 由 Android Keystore 加密保存在本机，待发送记录将提交给该密钥所属账户。", 13, Ui.MUTED, false));

        boolean hasKey = settings.hasKey(ring);
        EditText apiKey = new EditText(activity);
        apiKey.setSingleLine();
        apiKey.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        apiKey.setSaveEnabled(false);
        apiKey.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        apiKey.setHint(hasKey ? "输入新 API key 以更换" : "Intervals.icu API key");
        panel.addView(apiKey);
        CheckBox forget = check(activity, panel, "忘记本机保存的 API key", false);
        forget.setEnabled(hasKey);

        CheckBox feishu = check(activity, panel, "自动同步到飞书与电脑", settings.enabled(ring, RingStore.FEISHU));
        panel.addView(ui.text("写入飞书多维表格（含夜间纯化体征、心率曲线特征与睡眠分段，供健康预警引擎分析）；默认静默同步不刷屏。配置由 Android Keystore 加密保存。", 13, Ui.MUTED, false));
        boolean hasFeishu = settings.hasFeishuConfig(ring);
        EditText feishuJson = new EditText(activity);
        feishuJson.setSingleLine();
        feishuJson.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        feishuJson.setSaveEnabled(false);
        feishuJson.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        feishuJson.setHint(hasFeishu ? "输入新飞书同步配置 JSON 以更换" : "粘贴飞书同步配置 JSON");
        panel.addView(feishuJson);
        CheckBox forgetFeishu = check(activity, panel, "忘记本机保存的飞书配置", false);
        forgetFeishu.setEnabled(hasFeishu);

        Runnable updateControls = () -> {
            health.setEnabled(local.isChecked() && healthAvailable);
            cloud.setEnabled(local.isChecked() && !forget.isChecked());
            apiKey.setEnabled(cloud.isEnabled() && cloud.isChecked());
            feishu.setEnabled(local.isChecked() && !forgetFeishu.isChecked());
            feishuJson.setEnabled(feishu.isEnabled() && feishu.isChecked());
        };
        local.setOnCheckedChangeListener((button, checked) -> updateControls.run());
        cloud.setOnCheckedChangeListener((button, checked) -> updateControls.run());
        forget.setOnCheckedChangeListener((button, checked) -> {
            if (checked) {
                cloud.setChecked(false);
                apiKey.setText("");
            }
            updateControls.run();
        });
        feishu.setOnCheckedChangeListener((button, checked) -> updateControls.run());
        forgetFeishu.setOnCheckedChangeListener((button, checked) -> {
            if (checked) {
                feishu.setChecked(false);
                feishuJson.setText("");
            }
            updateControls.run();
        });
        updateControls.run();

        android.widget.ScrollView scroll = new android.widget.ScrollView(activity);
        scroll.addView(panel);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("后台同步设置").setView(scroll)
                .setNegativeButton("取消", null).setPositiveButton("保存", null).create();
        dialog.show();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            boolean collect = local.isChecked();
            boolean sendHealth = collect && healthAvailable && health.isChecked();
            boolean sendCloud = collect && cloud.isChecked() && !forget.isChecked();
            boolean eraseKey = forget.isChecked();
            String key = sendCloud ? apiKey.getText().toString().trim() : "";
            if (sendCloud && !hasKey && key.isEmpty()) {
                apiKey.setError("请输入用于自动上传的 API key");
                return;
            }
            boolean sendFeishu = collect && feishu.isChecked() && !forgetFeishu.isChecked();
            boolean eraseFeishu = forgetFeishu.isChecked();
            String rawFeishu = sendFeishu ? feishuJson.getText().toString().trim() : "";
            if (sendFeishu && !hasFeishu && rawFeishu.isEmpty()) {
                feishuJson.setError("请粘贴飞书同步配置 JSON");
                return;
            }
            String normalizedFeishu = "";
            if (sendFeishu && !rawFeishu.isEmpty()) {
                try {
                    normalizedFeishu = FeishuSync.Config.parse(rawFeishu).toJsonString();
                } catch (IllegalArgumentException e) {
                    feishuJson.setError(e.getMessage());
                    return;
                }
            }
            final String feishuPayload = normalizedFeishu;
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
            runtime.storage.execute(() -> {
                try {
                    if (!ring.equals(settings.ring())) throw new IllegalStateException("戒指已切换");
                    int targets = (sendHealth ? RingStore.HEALTH : 0)
                            | (sendCloud ? RingStore.INTERVALS : 0)
                            | (sendFeishu ? RingStore.FEISHU : 0);
                    int newlyEnabled = targets & ~settings.targets(ring);
                    if (newlyEnabled != 0) runtime.db.seed(ring, LocalDate.now(), newlyEnabled);
                    settings.update(ring, collect, sendHealth, sendCloud, key, eraseKey,
                            sendFeishu, feishuPayload, eraseFeishu);
                    SyncJobs.reconcile(activity, settings);
                    SyncJobs.requestExports(activity, settings, ring);
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        apiKey.setText("");
                        feishuJson.setText("");
                        dialog.dismiss();
                        updated.run();
                        if (sendHealth) requestHealth(activity);
                    });
                } catch (GeneralSecurityException | RuntimeException e) {
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed() || !dialog.isShowing()) return;
                        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(true);
                        Toast.makeText(activity, "无法保存后台同步设置", Toast.LENGTH_LONG).show();
                    });
                }
            });
        });
    }

    private static void requestHealth(Activity activity) {
        List<String> missing = new ArrayList<>();
        for (String permission : HealthExport.permissions(null))
            if (activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        if (!missing.isEmpty()) activity.requestPermissions(missing.toArray(new String[0]), HEALTH_PERMISSION);
    }

    private static CheckBox check(Activity activity, LinearLayout panel, String label, boolean checked) {
        CheckBox box = new CheckBox(activity);
        box.setText(label);
        box.setChecked(checked);
        panel.addView(box);
        return box;
    }
}
