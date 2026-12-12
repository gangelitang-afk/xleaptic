package io.github.xleaptic;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.*;

import io.github.xleaptic.ble.RingClient;
import io.github.xleaptic.protocol.Gesture;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final int BLE_PERMISSION = 10, ENABLE_BT = 11, HEALTH_PERMISSION = 12, LOCATION_SETTINGS = 13;
    private final Map<String, RingClient.Discovery> found = new LinkedHashMap<>();
    private SyncRuntime runtime;
    private ExecutorService storage;
    private ExecutorService network;
    private static final Comparator<RingClient.Discovery> DISCOVERY_ORDER = Comparator
            .comparing((RingClient.Discovery d) -> !d.connectable)
            .thenComparing(d -> d.match).thenComparing(d -> d.source);
    private boolean showOtherDevices;
    private Ui ui;
    private RingSession session;
    private RingClient client;
    private GesturePanel gestures;
    private PcRelayDialog relayDialog;
    private RingStore db;
    private SharedPreferences prefs;
    private RingClient.State state = RingClient.State.IDLE;
    private String status = "尚未连接戒指", address = "", deviceName = "", pendingAddress;
    private boolean devicePage, uploading, feishuUploading, closing, awaitingBluetoothResult, resumed, visible;
    private int battery = -1, days;
    private LocalDate date = LocalDate.now();
    private DayLog day = new DayLog(date, Collections.emptyList());
    private LocalDate pendingHealth;
    private String pendingHealthRing;
    private LinearLayout root, content, nav, discoveries;
    private TextView pageTitle;
    private ScrollView scroll;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("device", MODE_PRIVATE);
        address = prefs.getString("address", "");
        deviceName = prefs.getString("name", "");
        days = prefs.getInt("days", 1);
        if (saved != null) {
            devicePage = saved.getBoolean("devicePage");
            date = LocalDate.parse(saved.getString("date", LocalDate.now().toString()));
            awaitingBluetoothResult = saved.getBoolean("awaitingBluetoothResult");
            pendingAddress = saved.getString("pendingAddress");
        }
        runtime = SyncRuntime.get(this);
        db = runtime.db;
        storage = runtime.storage;
        network = runtime.network;
        ui = new Ui(this);
        session = RingSession.get(this);
        client = session.client;
        gestures = new GesturePanel(this, session, () -> address, this::ready);
        relayDialog = new PcRelayDialog(this, ui, session);
        root = ui.col(); root.setBackgroundColor(Ui.PAPER);
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        android.view.View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(decor.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        if (Build.VERSION.SDK_INT >= 35) getWindow().getInsetsController()
                .setSystemBarsAppearance(android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                        android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        LinearLayout heading = ui.row(); ui.pad(heading, 20, 12);
        pageTitle = ui.text("", 28, Ui.INK, true); ui.flex(heading, pageTitle);
        TextView brand = ui.text(getString(R.string.app_name), 17, Ui.GREEN, true);
        brand.setTypeface(Typeface.create("sans-serif", Typeface.BOLD_ITALIC)); heading.addView(brand);
        root.addView(heading);
        scroll = new ScrollView(this); scroll.setFillViewport(true);
        content = ui.col(); ui.pad(content, 16, 6); scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        nav = ui.row(); ui.pad(nav, 14, 8); root.addView(nav);
        setContentView(root);
        session.attach(this);
        render(false);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out); out.putBoolean("devicePage", devicePage); out.putString("date", date.toString());
        out.putBoolean("awaitingBluetoothResult", awaitingBluetoothResult);
        if (awaitingBluetoothResult) out.putString("pendingAddress", pendingAddress);
    }
    @Override protected void onStart() {
        super.onStart();
        visible = true;
        SyncJobs.reconcile(this, runtime.settings);
        SyncJobs.requestExports(this, runtime.settings, address);
        if (!address.isEmpty() && state == RingClient.State.IDLE && !awaitingBluetoothResult
                && !RingHandoff.isPaused(this, address))
            connectTo(address);
        render(false);
        loadDay();
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        updateGesturePermission();
    }
    @Override protected void onPause() {
        resumed = false;
        super.onPause();
    }
    @Override protected void onStop() {
        visible = false;
        session.releaseIdleConnection();
        super.onStop();
    }

    @Override protected void onDestroy() {
        closing = true;
        gestures.close();
        relayDialog.close();
        session.detach(this);
        super.onDestroy();
    }

    private void render(boolean resetScroll) {
        if (closing) return;
        int scrollY = resetScroll ? 0 : scroll.getScrollY();
        pageTitle.setText(devicePage ? "我的戒指" : "健康记录");
        content.removeAllViews(); nav.removeAllViews(); discoveries = null;
        if (devicePage) showDevice(); else new Dashboard(ui).show(content, day,
                () -> changeDate(date.minusDays(1)), () -> changeDate(date.plusDays(1)), this::pickDate,
                () -> page(true), this::health, this::intervals, this::feishu);
        ui.gap(content, 18);
        tab("健康记录", false); ui.gap(nav, 8); tab("我的戒指", true);
        scroll.post(() -> scroll.scrollTo(0, scrollY));
    }

    private void tab(String name, boolean device) {
        Button b = ui.button(name, device == devicePage, () -> page(device));
        b.setSelected(device == devicePage); ui.flex(nav, b);
    }
    private void page(boolean device) { devicePage = device; render(true); }

    private void changeDate(LocalDate next) {
        date = next; day = new DayLog(date, Collections.emptyList()); render(true); loadDay();
    }
    private void pickDate() {
        DatePickerDialog picker = new DatePickerDialog(this, (v, y, m, d) -> changeDate(LocalDate.of(y, m+1, d)),
                date.getYear(), date.getMonthValue()-1, date.getDayOfMonth());
        picker.getDatePicker().setMaxDate(System.currentTimeMillis()); picker.show();
    }
    private void loadDay() {
        LocalDate requested = date; String ring = address;
        storage.execute(() -> {
            try {
                DayLog loaded = db.read(ring, requested);
                runOnUiThread(() -> {
                    if (!closing && ring.equals(address) && requested.equals(date)) {
                        day = loaded;
                        if (!devicePage) render(false);
                    }
                });
            } catch (RuntimeException e) { error("读取本地记录失败", e); }
        });
    }

    private boolean ready() { return state == RingClient.State.READY; }

    private void showDevice() {
        boolean paused = state == RingClient.State.IDLE && RingHandoff.isPaused(this, address);
        LinearLayout card = ui.col(); ui.pad(card, 18, 17); card.setBackground(ui.shape(Ui.FOREST, 18));
        card.addView(ui.text(deviceName.isEmpty() ? "Leaptic 戒指" : deviceName, 23, Ui.WHITE, true));
        ui.gap(card, 5); card.addView(ui.text(status, 15, Ui.MINT, false));
        if (paused) card.addView(ui.text("xLeaptic 已暂停自动重连。请在另一台设备上连接戒指。如果手机上还有其他应用连着戒指，请先在该应用中断开。", 14, Ui.MINT, false));
        if (!address.isEmpty()) { ui.gap(card, 5); card.addView(ui.text(address
                + (battery >= 0 ? "   ·   电量 " + battery + "%" : ""), 13, 0xffd0ded2, false)); }
        content.addView(card); ui.gap(content, 10);
        if (state == RingClient.State.IDLE || state == RingClient.State.SCANNING) {
            if (!address.isEmpty() && state == RingClient.State.IDLE)
                action(paused ? "重新连接戒指" : "连接上次使用的戒指", true, true, () -> beginBluetooth(address));
            if (state == RingClient.State.SCANNING) action("停止扫描", true, false, client::disconnect);
            else action("扫描附近戒指", true, address.isEmpty(), () -> beginBluetooth(null));
            discoveries = ui.col(); content.addView(discoveries); renderDevices();
        } else {
            String label = state == RingClient.State.CONNECTING ? "取消连接"
                    : state == RingClient.State.SYNCING ? "中止操作并断开戒指" : "断开戒指连接";
            action(label, true, false, session::disconnectByUser);
        }

        ui.section(content, "健康同步");
        long last = prefs.getLong("sync." + address, 0);
        String stamp = last == 0 ? "尚无同步记录" : "上次同步  " + Instant.ofEpochMilli(last).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm")) + prefs.getString("result." + address, "");
        content.addView(ui.text(stamp, 14, Ui.MUTED, false)); ui.gap(content, 8);
        LinearLayout actions = ui.row(); Button period = ui.button("最近 " + days + " 天 ▾", false, this::chooseDays);
        ui.enable(period, state != RingClient.State.SYNCING); ui.flex(actions, period); ui.gap(actions, 8);
        Button sync = ui.button("开始同步", true, () -> client.sync(days));
        ui.enable(sync, ready()); ui.flex(actions, sync); content.addView(actions);
        showBackgroundSync();
        ui.section(content, "戒指设置");
        action("监测项目与频率", ready(), false, this::monitorSettings);
        action("手势与动作", ready(), false, () -> gestures.open());
        action("转发手势到电脑", true, false, () -> relayDialog.show(prefs.getString("pc_relay_host", "")));
        if (session.forwardsToPc()) content.addView(ui.text(session.relayStatus(), 14, Ui.MUTED, false));
        action("让戒指震动", ready(), false, client::findRing);
        action("管理闹钟", !address.isEmpty() && state != RingClient.State.SYNCING, false,
                () -> io.github.xleaptic.ble.DeviceDialogs.alarms(this, client, address));
    }

    private void showBackgroundSync() {
        ui.section(content, "后台同步");
        SyncSettings settings = runtime.settings;
        if (!settings.collects(address)) content.addView(ui.text("已关闭", 14, Ui.MUTED, false));
        else {
            backgroundStatus("采集", 0);
            if (settings.enabled(address, RingStore.HEALTH)) backgroundStatus("Health Connect", RingStore.HEALTH);
            if (settings.enabled(address, RingStore.INTERVALS)) backgroundStatus("Intervals.icu", RingStore.INTERVALS);
            if (settings.enabled(address, RingStore.FEISHU)) backgroundStatus("飞书", RingStore.FEISHU);
        }
        ui.gap(content, 6);
        action("后台同步设置", !address.isEmpty(), false,
                () -> AutoSyncDialog.show(this, ui, runtime, address, () -> render(false)));
    }

    private void backgroundStatus(String label, int target) {
        SyncSettings settings = runtime.settings;
        long at = settings.statusTime(address, target);
        String stamp = at == 0 ? "" : " · " + Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"));
        String detail = settings.status(address, target);
        if (target == RingStore.INTERVALS && settings.rejectedKey(address))
            detail = "API key 被拒绝，请重新填写";
        else if (target == RingStore.FEISHU && settings.feishuRejected(address))
            detail = "飞书配置被拒绝，请重新填写";
        content.addView(ui.text(label + "  " + detail + stamp, 14, Ui.MUTED, false));
    }

    private void action(String name, boolean enabled, boolean primary, Runnable action) {
        Button b = ui.button(name, primary, action); ui.enable(b, enabled); content.addView(b); ui.gap(content, 6);
    }
    private void renderDevices() {
        if (discoveries == null) return;
        discoveries.removeAllViews();
        if (found.isEmpty()) { showOtherDevices = false; return; }
        List<RingClient.Discovery> devices = new ArrayList<>(found.values());
        devices.sort(DISCOVERY_ORDER);
        int others = 0;
        for (RingClient.Discovery device : devices) {
            if (device.match == RingClient.Match.UNKNOWN) others++;
            else showDiscovery(device);
        }
        if (others == 0) return;
        Button toggle = ui.button((showOtherDevices ? "收起" : "展开") + "其他蓝牙设备（" + others + "）",
                false, () -> { showOtherDevices = !showOtherDevices; renderDevices(); });
        discoveries.addView(toggle);
        if (showOtherDevices) {
            ui.gap(discoveries, 6);
            for (RingClient.Discovery device : devices)
                if (device.match == RingClient.Match.UNKNOWN) showDiscovery(device);
        }
    }
    private String discoveryLabel(RingClient.Discovery device) {
        String title;
        switch (device.match) {
            case LAST_USED: title = "上次使用的戒指"; break;
            case COMMAND_SERVICE: title = "匹配戒指服务"; break;
            case NAME: title = "疑似戒指"; break;
            default: title = device.name.isEmpty() ? "未命名设备" : device.name;
        }
        String name = device.name.isEmpty() && device.match == RingClient.Match.LAST_USED ? deviceName : device.name;
        if (device.match != RingClient.Match.UNKNOWN && !name.isEmpty()) title += " · " + name;
        String detail;
        switch (device.source) {
            case CONNECTED: detail = "系统已连接"; break;
            case BONDED: detail = "已配对"; break;
            default: detail = device.rssi + " dBm";
        }
        if (!device.connectable) detail += " · 广播不可连接";
        return title + "\n" + device.address + " · " + detail;
    }
    private void showDiscovery(RingClient.Discovery device) {
        Button row = ui.button(discoveryLabel(device), device.connectable && device.match != RingClient.Match.UNKNOWN,
                () -> beginBluetooth(device.address));
        ui.enable(row, device.connectable);
        row.setTag(device.address);
        row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = ui.dp(6);
        discoveries.addView(row, params);
    }
    private void chooseDays() {
        int[] values = {1,3,7};
        new AlertDialog.Builder(this).setTitle("补拉范围").setItems(new String[]{"今天","最近 3 天","最近 7 天"}, (d,i) -> {
            days = values[i]; prefs.edit().putInt("days", days).apply(); render(false);
        }).show();
    }
    private void monitorSettings() {
        io.github.xleaptic.ble.MonitoringDialog.show(this, client);
    }

    private String[] blePermissions() {
        if (Build.VERSION.SDK_INT >= 31) return pendingAddress != null
                ? new String[]{Manifest.permission.BLUETOOTH_CONNECT}
                : new String[]{Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT};
        return pendingAddress == null && locationAvailable()
                ? new String[]{Manifest.permission.ACCESS_FINE_LOCATION} : new String[0];
    }
    private void beginBluetooth(String mac) {
        pendingAddress = mac;
        for (String permission : blePermissions()) if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(blePermissions(), BLE_PERMISSION);
            awaitingBluetoothResult = true;
            return;
        }
        continueBluetooth();
    }
    private void connectTo(String mac) {
        pendingAddress = mac;
        RingClient.Discovery device = found.get(mac);
        String connectingName = mac.equals(address) ? deviceName : "";
        if (device != null && !device.name.isEmpty()) connectingName = device.name;
        session.connect(mac, connectingName);
    }
    private void continueBluetooth() {
        BluetoothManager bt = getSystemService(BluetoothManager.class);
        BluetoothAdapter adapter = bt == null ? null : bt.getAdapter();
        if (adapter == null) { message("此设备没有蓝牙适配器"); return; }
        try {
            if (!adapter.isEnabled()) {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BT);
                awaitingBluetoothResult = true;
                return;
            }
            if (pendingAddress == null) {
                boolean locationOff = Build.VERSION.SDK_INT <= 30 && !locationAvailable();
                boolean scanNearby = Build.VERSION.SDK_INT >= 31 || !locationOff &&
                        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
                found.clear(); renderDevices();
                session.scan(scanNearby);
                if (locationOff) {
                    new AlertDialog.Builder(this).setMessage("已检查系统已知戒指。打开定位可继续扫描新的附近设备。")
                            .setNegativeButton("返回设备列表",null).setPositiveButton("打开定位设置",(d,w) -> {
                                startActivityForResult(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS), LOCATION_SETTINGS);
                                awaitingBluetoothResult = true;
                            }).show();
                }
            } else {
                RingHandoff.resume(this, pendingAddress);
                connectTo(pendingAddress);
            }
        } catch (SecurityException e) { error("蓝牙权限已撤销",e); }
        catch (RuntimeException e) { error("无法使用蓝牙",e); }
    }
    private boolean locationAvailable() {
        LocationManager lm = getSystemService(LocationManager.class);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= 28) return lm.isLocationEnabled();
        return Settings.Secure.getInt(getContentResolver(),Settings.Secure.LOCATION_MODE,0) != Settings.Secure.LOCATION_MODE_OFF;
    }
    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if (request == ENABLE_BT || request == LOCATION_SETTINGS) awaitingBluetoothResult = false;
        if (request == ENABLE_BT && result == RESULT_OK || request == LOCATION_SETTINGS && locationAvailable())
            beginBluetooth(pendingAddress);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request == PcRelayDialog.NETWORK_PERMISSION) {
            relayDialog.onPermissionResult(grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED);
        } else if (request == BLE_PERMISSION) {
            awaitingBluetoothResult = false;
            for (String p : blePermissions()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                if (Build.VERSION.SDK_INT <= 30 && pendingAddress == null) {
                    continueBluetooth();
                    message("定位权限未开启，仅显示系统已知戒指");
                    return;
                }
                message("扫描和连接需要蓝牙权限。可在系统的应用权限中开启。"); return;
            }
            continueBluetooth();
        } else if (request == HEALTH_PERMISSION && Build.VERSION.SDK_INT >= 34 && pendingHealth != null) writeHealth();
        else if (request == AutoSyncDialog.HEALTH_PERMISSION && Build.VERSION.SDK_INT >= 34) {
            for (String permission : HealthExport.permissions(null)) {
                if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    runtime.settings.status(address, RingStore.HEALTH, "部分或全部写入权限未获授权");
                    message("Health Connect 只会写入已获授权的类型");
                    break;
                }
            }
            SyncJobs.requestExports(this, runtime.settings, address);
            render(false);
        }
    }

    void onDevice(RingClient.Discovery device) {
        RingClient.Discovery previous = found.get(device.address);
        if (previous != null) device = previous.merge(device);
        found.put(device.address, device);
        if (discoveries == null) return;
        if (previous == null || DISCOVERY_ORDER.compare(previous, device) != 0) {
            renderDevices();
        } else {
            Button row = discoveries.findViewWithTag(device.address);
            if (row != null) {
                String label = discoveryLabel(device);
                if (!label.contentEquals(row.getText())) row.setText(label);
            }
        }
    }
    void onState(RingClient.State next, String detail) {
        String connectedRing = prefs.getString("address", "");
        if (!connectedRing.equals(address) || next == RingClient.State.READY && state == RingClient.State.CONNECTING) {
            address = connectedRing;
            deviceName = prefs.getString("name", "");
            day = new DayLog(date, Collections.emptyList()); loadDay(); found.clear();
        }
        if (next == RingClient.State.IDLE) battery = -1;
        state = next; status = detail;
        if (devicePage) render(false);
    }
    void onBattery(int percent) { battery = percent; if (devicePage) render(false); }
    boolean isVisible() { return visible; }
    boolean handlesForegroundGestures() { return resumed && !isFinishing(); }
    boolean previewGesture(String ring, Gesture gesture) { return gestures.preview(ring, gesture); }
    void updateGesturePermission() { gestures.updatePermission(); }
    void updateRelayStatus() {
        relayDialog.update();
        if (devicePage) render(false);
    }
    void onSyncSaved(String detail) {
        status = detail;
        render(false);
        loadDay();
    }
    void onSyncSaveError(Exception e) { error("保存戒指数据失败", e); }

    private void health() {
        if (Build.VERSION.SDK_INT < 34) { message("系统健康数据写入需要 Android 14 或更高版本。"); return; }
        List<String> needed = HealthExport.permissions(day);
        if (needed.isEmpty()) { message("当天没有可写入的心率、血氧、分段步数或睡眠记录"); return; }
        pendingHealth = day.date; pendingHealthRing = address;
        List<String> missing = new ArrayList<>();
        for (String p : needed) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        if (missing.isEmpty()) writeHealth(); else requestPermissions(missing.toArray(new String[0]), HEALTH_PERMISSION);
    }
    private void writeHealth() {
        LocalDate requested = pendingHealth;
        String ring = pendingHealthRing;
        pendingHealth = null;
        pendingHealthRing = null;
        runtime.health.execute(() -> {
            try {
                HealthExport.Result result = HealthExport.write(this, ring, db.read(ring, requested),
                        db.nextHealthVersion(), 0, () -> true);
                runOnUiThread(() -> message(result.message));
            } catch (RuntimeException e) { error("无法写入 Health Connect", e); }
        });
    }

    private void intervals() {
        if (uploading) { message("正在上传"); return; }
        LocalDate requested = date;
        String ring = address;
        storage.execute(() -> {
            try {
                JSONObject values = db.wellness(ring, requested);
                runOnUiThread(() -> { if (!closing) promptUpload(ring, requested, values); });
            } catch (Exception e) { error("生成当天汇总失败",e); }
        });
    }

    private void promptUpload(String ring, LocalDate date, JSONObject values) {
        if (values.length()==0) { message("当天没有可上传的汇总指标"); return; }
        LinearLayout p = ui.col(); ui.pad(p,22,8);
        List<String> fields = new ArrayList<>();
        if (values.has("steps")) fields.add("步数");
        if (values.has("hrvSDNN")) fields.add("HRV SDNN");
        if (values.has("sleepSecs")) fields.add("睡眠时长");
        if (values.has("avgSleepingHR")) fields.add("睡眠心率");
        p.addView(ui.text("将上传 " + date + " 的可用日汇总（步数、HRV SDNN、睡眠时长、睡眠心率）。当前有 "
                + String.join("、", fields) + "。", 15, Ui.INK, false));
        EditText key = new EditText(this); key.setSingleLine();
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setHint("API key（仅用于本次上传）"); key.setSaveEnabled(false);
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO); p.addView(key);
        AlertDialog d = new AlertDialog.Builder(this).setTitle("上传当天汇总").setView(p)
                .setNegativeButton("取消",null).setPositiveButton("上传",null).create();
        d.show(); d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String secret = key.getText().toString().trim();
            if (secret.isEmpty()) { key.setError("请输入 API key"); return; }
            key.setText(""); d.dismiss(); uploading = true;
            network.execute(() -> {
                String result;
                try {
                    JSONObject latest = db.wellness(ring, date);
                    if (latest.length() == 0) result = "当天没有可上传的汇总指标";
                    else {
                        Intervals.upload(latest, secret);
                        result = "已上传 " + date + " 的汇总";
                    }
                }
                catch (Exception e) { result = "上传失败 · " + e.getMessage(); }
                String feedback = result;
                runOnUiThread(() -> { uploading=false; message(feedback); });
            });
        });
    }

    private void feishu() {
        if (feishuUploading) { message("正在同步到飞书"); return; }
        if (address.isEmpty()) { message("请先连接戒指"); return; }
        if (!runtime.settings.hasFeishuConfig(address)) {
            message("请先在「我的戒指 → 后台同步设置」中粘贴飞书同步配置 JSON");
            return;
        }
        LocalDate requested = date;
        String ring = address;
        feishuUploading = true;
        storage.execute(() -> {
            try {
                FeishuSync.Config cfg = runtime.settings.feishuConfig(ring);
                JSONObject summary = db.feishuSummary(ring, requested);
                if (!FeishuSync.hasUsefulMetrics(summary)) {
                    runOnUiThread(() -> { feishuUploading = false; message("当天没有可推送到飞书的体征记录"); });
                    return;
                }
                network.execute(() -> {
                    String result;
                    try {
                        FeishuSync.syncDay(summary, cfg, true, null);
                        if (requested.equals(LocalDate.now()) && summary.optLong("sleepSecs", 0L) > 0L) {
                            runtime.settings.markSleepCardSent(ring, requested.toString());
                        }
                        result = "已同步 " + requested + " 到飞书并发送体征卡片";
                    } catch (Exception e) {
                        result = "飞书推送失败 · " + e.getMessage();
                    }
                    String feedback = result;
                    runOnUiThread(() -> { feishuUploading = false; message(feedback); });
                });
            } catch (Exception e) {
                runOnUiThread(() -> { feishuUploading = false; message("读取飞书配置失败 · " + e.getMessage()); });
            }
        });
    }

    private void message(String msg) {
        if (!closing) Toast.makeText(this,msg,Toast.LENGTH_LONG).show();
    }
    private void error(String msg, Exception e) { runOnUiThread(() -> message(msg + " · " + e.getMessage())); }
}
