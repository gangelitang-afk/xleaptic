package io.github.xleaptic;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.InputType;
import android.widget.*;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import io.github.xleaptic.ble.RingClient;
import io.github.xleaptic.GestureActions.Action;
import io.github.xleaptic.protocol.Gesture;
import io.github.xleaptic.protocol.RingTouch;

final class GesturePanel {
    private final Activity activity;
    private final RingSession session;
    private final RingClient ring;
    private final Supplier<String> activeRing;
    private final BooleanSupplier ready;
    private final SharedPreferences preferences;
    private final Ui ui;
    private AlertDialog panel, editor;
    private TextView stateText, preview;
    private Button modeButton, permissionButton;
    private LinearLayout rows;
    private String editing;
    private Integer observed;
    private long generation;

    GesturePanel(Activity activity, RingSession session, Supplier<String> activeRing, BooleanSupplier ready) {
        this.activity = activity;
        this.session = session;
        ring = session.client;
        this.activeRing = activeRing;
        this.ready = ready;
        ui = new Ui(activity);
        preferences = GestureActions.preferences(activity);
    }

    void close() {
        generation++;
        if (editor != null) editor.dismiss();
        if (panel != null && panel.isShowing()) {
            ring.clearPendingGestures();
            panel.dismiss();
        }
    }
    private void toast(String text) {
        if (!activity.isDestroyed()) Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }
    private static String label(Gesture gesture) {
        switch (gesture) {
            case SWIPE_UP: return "上滑";
            case SWIPE_DOWN: return "下滑";
            case SINGLE_TAP: return "单击";
            case DOUBLE_TAP: return "双击";
            case TRIPLE_TAP: return "三击";
            case LONG_PRESS: return "长按";
            default: throw new AssertionError(gesture);
        }
    }
    private Action action(String address, Gesture gesture) {
        return GestureActions.action(preferences, address + "." + gesture);
    }
    private boolean enabled(String address) { return GestureActions.enabled(preferences, address); }
    private boolean visible(long token) {
        return token == generation && panel != null && panel.isShowing() && editing.equals(activeRing.get());
    }

    void open() {
        ring.clearPendingGestures();
        editing = activeRing.get();
        final long token = ++generation;
        observed = null;
        LinearLayout form = ui.col(); ui.pad(form, 20, 10);
        stateText = ui.text("正在读取戒指模式…", 15, Ui.INK, false); form.addView(stateText);
        ui.gap(form, 6);
        modeButton = ui.button("启用自定义手势", true, this::toggle);
        modeButton.setEnabled(false); form.addView(modeButton);
        ui.gap(form, 8);
        permissionButton = ui.button("", false,
                () -> activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        updatePermission(); form.addView(permissionButton);
        form.addView(ui.text("跨应用打开应用、点按、滑屏和快门需要在系统中启用「"
                + activity.getString(R.string.ring_control_label)
                + "」。只使用窗口位置和应用包名核对触控目标。", 14, Ui.MUTED, false));
        ui.gap(form, 12);
        form.addView(ui.text("此页用于预览手势。关闭预览或切到目标应用后，再做手势即可执行绑定的动作。",
                14, Ui.MUTED, false));
        preview = ui.text("等待戒指手势…", 14, Ui.MUTED, false);
        form.addView(preview); ui.gap(form, 8);
        rows = ui.col(); form.addView(rows); renderRows();
        ScrollView scroll = new ScrollView(activity); scroll.addView(form);
        panel = new AlertDialog.Builder(activity).setTitle("手势与动作").setView(scroll)
                .setPositiveButton("关闭预览", null).show();
        panel.setOnDismissListener(dialog -> { if (generation == token) ring.clearPendingGestures(); });
        ring.readGestureMode(mode -> {
            if (!visible(token)) return;
            observed = mode;
            updateMode();
        });
    }

    void updatePermission() {
        if (permissionButton != null) permissionButton.setText(session.canControlOtherApps()
                ? "跨应用控制已开启 · 系统设置" : "开启跨应用控制");
    }

    private void updateMode() {
        boolean claimed = enabled(editing);
        boolean recovery = preferences.contains(editing + ".previous") && !claimed;
        if (observed == null) {
            stateText.setText("无法读取戒指模式，请重新连接后再试。");
            modeButton.setEnabled(false); return;
        }
        if (claimed && observed != RingTouch.EVENT_MODE) {
            preferences.edit().remove(editing + ".enabled").remove(editing + ".previous").apply();
            session.setChangingMode(false);
            claimed = false;
        }
        stateText.setText(claimed ? "自定义手势已启用。\n连续 5 分钟没有触控操作，戒指触控会休眠。双击戒指触控区即可唤醒，再做手势。"
                : recovery ? "上次切换未确认，可以恢复先前模式。"
                : "启用后，戒指将发送手势事件。停用可恢复启用前的触控模式。");
        modeButton.setText(claimed || recovery ? "停用并恢复原模式" : "启用自定义手势");
        modeButton.setEnabled(true);
    }

    private void toggle() {
        if (!ready.getAsBoolean() || observed == null || !editing.equals(activeRing.get())) {
            toast("请重新连接戒指"); return;
        }
        final String address = editing;
        final long token = generation;
        modeButton.setEnabled(false);
        ring.readGestureMode(current -> {
            if (!visible(token)) return;
            if (current == null) { observed = null; updateMode(); return; }
            boolean enabling = !preferences.contains(address + ".previous") && !enabled(address);
            int target;
            if (enabling) {
                preferences.edit().putInt(address + ".previous", current).apply();
                target = RingTouch.EVENT_MODE;
            } else {
                target = preferences.getInt(address + ".previous", current);
                // A different app may already have selected a new mode since our last read.
                if (current != RingTouch.EVENT_MODE && current != 0) target = current;
            }
            final int requested = target;
            session.setChangingMode(true);
            java.util.function.Consumer<Boolean> done = ok -> {
                if (ok) {
                    SharedPreferences.Editor edit = preferences.edit();
                    if (enabling) edit.putBoolean(address + ".enabled", true);
                    else edit.remove(address + ".enabled").remove(address + ".previous");
                    edit.apply();
                }
                session.setChangingMode(false);
                if (visible(token)) {
                    observed = ok ? requested : null;
                    updateMode();
                    if (!ok) stateText.setText("戒指未确认切换。重新打开此页可读取状态并恢复。");
                }
            };
            if (current == requested) done.accept(true);
            else ring.writeGestureMode(requested, done);
        });
    }

    private void renderRows() {
        rows.removeAllViews();
        for (Gesture gesture : Gesture.values()) {
            Action selected = action(editing, gesture);
            String key = editing + "." + gesture;
            String value = selected.label;
            if (selected == Action.LAUNCH || selected == Action.BROADCAST
                    || selected == Action.SHUTTER || selected == Action.TAP
                    || selected == Action.VOICE_RECORDER)
                value = preferences.getString(key + ".label", value);
            Button row = ui.button(label(gesture) + "　·　" + value, false, () -> pickAction(gesture));
            rows.addView(row); ui.gap(rows, 4);
        }
    }
    private void pickAction(Gesture gesture) {
        Action[] values = Action.values();
        String[] options = new String[values.length];
        for (int i = 0; i < values.length; i++) options[i] = values[i].label;
        editor = new AlertDialog.Builder(activity).setTitle(label(gesture) + "执行的动作")
                .setSingleChoiceItems(options, action(editing, gesture).ordinal(), (dialog, i) -> {
                    dialog.dismiss();
                    if (values[i] == Action.LAUNCH || values[i] == Action.SHUTTER
                            || values[i] == Action.VOICE_RECORDER) pickApp(gesture, values[i]);
                    else if (values[i] == Action.TAP) pickPosition(gesture, Action.TAP, null, null);
                    else if (values[i] == Action.BROADCAST) pickAutomation(gesture);
                    else save(gesture, values[i], null, null);
                }).setNegativeButton("取消", null).show();
    }
    private void save(Gesture gesture, Action selected, String argument, String title) {
        save(gesture, selected, argument, title, null, null);
    }
    private void save(Gesture gesture, Action selected, String argument, String title, Integer x, Integer y) {
        String key = editing + "." + gesture;
        SharedPreferences.Editor change = preferences.edit().putString(key, selected.name())
                .putString(key + ".argument", argument).putString(key + ".label", title);
        if (x != null) change.putInt(key + ".x", x).putInt(key + ".y", y);
        else change.remove(key + ".x").remove(key + ".y");
        change.apply();
        renderRows();
    }
    private void pickApp(Gesture gesture, Action selected) {
        boolean camera = selected == Action.SHUTTER;
        boolean recorder = selected == Action.VOICE_RECORDER;
        Intent intent = camera ? new Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                : new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        PackageManager pm = activity.getPackageManager();
        Map<String, String> apps = new LinkedHashMap<>();
        pm.queryIntentActivities(intent, camera ? PackageManager.MATCH_DEFAULT_ONLY : 0).stream()
                .sorted((a, b) -> {
                    if (recorder) {
                        int pa = recorderPriority(a.activityInfo.packageName, a.loadLabel(pm).toString());
                        int pb = recorderPriority(b.activityInfo.packageName, b.loadLabel(pm).toString());
                        if (pa != pb) return Integer.compare(pa, pb);
                    }
                    return new ResolveInfo.DisplayNameComparator(pm).compare(a, b);
                }).forEachOrdered(app ->
                        apps.putIfAbsent(app.activityInfo.packageName, app.loadLabel(pm).toString()));
        if (apps.isEmpty()) {
            toast(camera ? "未找到支持系统拍照的相机应用" : "未找到可打开的应用");
            return;
        }
        String[] packages = apps.keySet().toArray(new String[0]);
        String[] names = apps.values().toArray(new String[0]);
        String title = camera ? "选择相机应用" : recorder ? "选择录音机应用（推荐自带录音机）" : "选择要打开的应用";
        editor = new AlertDialog.Builder(activity).setTitle(title)
                .setItems(names, (dialog, i) -> {
                    if (camera || recorder) pickPosition(gesture, selected, packages[i], names[i]);
                    else save(gesture, selected, packages[i], "打开 " + names[i]);
                })
                .setNegativeButton("取消", null).show();
    }

    private static int recorderPriority(String pkg, String name) {
        String p = pkg == null ? "" : pkg.toLowerCase(Locale.ROOT);
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        if (p.equals("com.coloros.soundrecorder") || p.equals("com.oplus.soundrecorder")
                || p.equals("com.heytap.soundrecorder")) return 0;
        if (n.contains("录音") || p.contains("soundrecorder") || p.contains("recorder")) return 1;
        return 2;
    }

    private void pickPosition(Gesture gesture, Action selected, String targetPackage, String targetName) {
        String key = editing + "." + gesture;
        boolean sameTarget = action(editing, gesture) == selected
                && java.util.Objects.equals(targetPackage, preferences.getString(key + ".argument", null));
        boolean recorder = selected == Action.VOICE_RECORDER;
        LinearLayout form = ui.col(); ui.pad(form, 20, 8);
        String hint = targetPackage == null
                ? "坐标从屏幕左上角起算。请填写 0–100 的整数，按实际使用的屏幕方向校准。"
                : recorder
                ? "已优先自动识别「开始录音」按钮，此坐标仅作兜底点按位置（默认 50%, 86% 适配 OPPO 录音机）。"
                : "坐标从屏幕左上角起算。请填写 0–100 的整数，按实际使用的屏幕方向校准。请先打开 "
                        + targetName + " 的拍照取景界面，再用戒指点按快门。";
        form.addView(ui.text(hint, 14, Ui.MUTED, false));
        EditText x = coordinate(form, "横向位置（%）", sameTarget ? preferences.getInt(key + ".x", 50) : 50);
        EditText y = coordinate(form, "纵向位置（%）", sameTarget ? preferences.getInt(key + ".y", recorder ? 86 : 50) : (recorder ? 86 : 50));
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(targetPackage == null ? "设置点按位置" : recorder ? "设置一键录音兜底位置" : "设置快门位置").setView(form)
                .setPositiveButton("保存", null).setNegativeButton("取消", null).show();
        editor = dialog;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            Integer horizontal = percent(x), vertical = percent(y);
            if (horizontal == null || vertical == null) return;
            String label = targetPackage == null ? selected.label
                    : (recorder ? "一键录音 · " : "快门 · ") + targetName;
            save(gesture, selected, targetPackage, label + "（" + horizontal + "%，" + vertical + "%）",
                    horizontal, vertical);
            dialog.dismiss();
        });
    }

    private EditText coordinate(LinearLayout form, String label, int value) {
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.format(Locale.getDefault(), "%d", value));
        input.setContentDescription(label);
        form.addView(ui.text(label, 14, Ui.INK, false));
        form.addView(input);
        return input;
    }

    private static Integer percent(EditText input) {
        try {
            int value = Integer.parseInt(input.getText().toString());
            if (value >= 0 && value <= 100) return value;
        } catch (NumberFormatException e) {
            // Empty and overflowing input use the same validation message.
        }
        input.setError("请输入 0–100 的整数");
        return null;
    }

    private void pickAutomation(Gesture gesture) {
        LinearLayout form = ui.col(); ui.pad(form, 20, 8);
        form.addView(ui.text("接收应用监听 io.github.xleaptic.action.RING_GESTURE。字符串参数 gesture 为 "
                + gesture.name() + "。", 14, Ui.MUTED, false));
        EditText input = new EditText(activity);
        input.setSingleLine(); input.setHint("接收应用包名");
        String key = editing + "." + gesture;
        if (action(editing,gesture) == Action.BROADCAST) input.setText(preferences.getString(key + ".argument", ""));
        form.addView(input);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("定向发送手势广播")
                .setView(form).setPositiveButton("保存", null).setNegativeButton("取消", null).show();
        editor = dialog;
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String pkg = input.getText().toString().trim();
            if (!pkg.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")) {
                input.setError("请输入完整的 Android 包名"); return;
            }
            save(gesture, Action.BROADCAST, pkg, "通知 " + pkg); dialog.dismiss();
        });
    }

    boolean preview(String address, Gesture gesture) {
        if (panel != null && panel.isShowing() && editing.equals(address)) {
            preview.setText("刚刚识别到 " + label(gesture) + "　"
                    + LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")));
            return true;
        }
        return false;
    }
}
