package io.github.xleaptic;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.List;

import io.github.xleaptic.GestureActions.Action;

public final class RingControlService extends AccessibilityService {
    private static final String[] RECORDER_LABELS = {
            "开始录音", "继续录音", "停止录音", "暂停录音", "完成录音", "录音", "Start recording", "Record"
    };
    private static final String[] RECORDER_ID_HINTS = {
            "record_btn", "start_record", "btn_record", "iv_record", "record_control", "record_pause"
    };
    private final Handler main = new Handler(Looper.getMainLooper());
    private RingSession session;
    private Runnable pendingRecord;

    @Override protected void onServiceConnected() {
        if (Build.VERSION.SDK_INT >= 33) setCacheEnabled(false);
        session = RingSession.get(this);
        session.attach(this);
    }

    @Override public boolean onUnbind(Intent intent) {
        cancelPendingRecord();
        if (session != null) session.detach(this);
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        cancelPendingRecord();
        if (session != null) session.detach(this);
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}
    @Override public void onInterrupt() {}

    void openApp(Intent launch) {
        if (unlocked() && focusedApp(null, null)) startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void cancelPendingRecord() {
        if (pendingRecord != null) {
            main.removeCallbacks(pendingRecord);
            pendingRecord = null;
        }
    }

    void launchAndRecord(String pkg, Intent launch, int x, int y, Runnable onStarted) {
        cancelPendingRecord();
        if (!unlocked()) {
            Toast.makeText(this, "请先解锁手机再使用一键录音", Toast.LENGTH_SHORT).show();
            return;
        }
        if (pkg == null || launch == null) {
            Toast.makeText(this, "找不到所选录音机应用", Toast.LENGTH_SHORT).show();
            return;
        }
        if (focusedApp(null, pkg)) {
            tryClickRecorder(pkg, x, y, onStarted);
            return;
        }
        startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        pollAndClickRecorder(pkg, x, y, onStarted, 12);
    }

    private void pollAndClickRecorder(String pkg, int x, int y, Runnable onStarted, int attemptsLeft) {
        Runnable task = () -> {
            if (!unlocked()) return;
            if (focusedApp(null, pkg)) {
                Runnable clickTask = () -> tryClickRecorder(pkg, x, y, onStarted);
                pendingRecord = clickTask;
                main.postDelayed(clickTask, 350);
            } else if (attemptsLeft > 1) {
                pollAndClickRecorder(pkg, x, y, onStarted, attemptsLeft - 1);
            }
        };
        pendingRecord = task;
        main.postDelayed(task, 250);
    }

    private void tryClickRecorder(String pkg, int x, int y, Runnable onStarted) {
        if (!unlocked() || !focusedApp(null, pkg)) return;
        if (clickRecorderNode(pkg)) {
            if (onStarted != null) onStarted.run();
            return;
        }
        if (performTouch(Action.TAP, pkg, x, y) && onStarted != null) onStarted.run();
    }

    @SuppressWarnings("deprecation")
    private boolean clickRecorderNode(String pkg) {
        List<AccessibilityWindowInfo> windows = getWindows();
        try {
            for (AccessibilityWindowInfo window : windows) {
                if (!window.isFocused() || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = Build.VERSION.SDK_INT >= 33 ? window.getRoot(0) : window.getRoot();
                if (root == null) return false;
                try {
                    CharSequence name = root.getPackageName();
                    if (name == null || !pkg.equals(name.toString())) return false;
                    AccessibilityNodeInfo target = findRecorderNode(root, 0);
                    if (target == null) return false;
                    try {
                        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    } finally {
                        target.recycle();
                    }
                } finally {
                    root.recycle();
                }
            }
            return false;
        } finally {
            for (AccessibilityWindowInfo window : windows) window.recycle();
        }
    }

    @SuppressWarnings("deprecation")
    private static AccessibilityNodeInfo findRecorderNode(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 14) return null;
        if (node.isVisibleToUser() && node.isClickable() && matchesRecorderNode(node)) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                AccessibilityNodeInfo found = findRecorderNode(child, depth + 1);
                if (found != null) return found;
            } finally {
                child.recycle();
            }
        }
        return null;
    }

    private static boolean matchesRecorderNode(AccessibilityNodeInfo node) {
        CharSequence desc = node.getContentDescription();
        CharSequence text = node.getText();
        if (matchesLabel(desc) || matchesLabel(text)) return true;
        String resId = node.getViewIdResourceName();
        if (!TextUtils.isEmpty(resId)) {
            String lower = resId.toLowerCase(java.util.Locale.ROOT);
            for (String hint : RECORDER_ID_HINTS) {
                if (lower.contains(hint)) return true;
            }
        }
        return false;
    }

    private static boolean matchesLabel(CharSequence cs) {
        if (TextUtils.isEmpty(cs)) return false;
        String s = cs.toString().trim();
        if (s.contains("列表") || s.contains("设置") || s.contains("录音机")) return false;
        for (String label : RECORDER_LABELS) {
            if (s.equalsIgnoreCase(label) || s.contains(label)) return true;
        }
        return false;
    }

    @SuppressWarnings("deprecation") // This is an input display, not a layout inside an activity window.
    void touch(Action action, String camera, int x, int y) {
        performTouch(action, camera, x, y);
    }

    @SuppressWarnings("deprecation")
    private boolean performTouch(Action action, String requiredPackage, int x, int y) {
        if (!unlocked() || (action == Action.SHUTTER && requiredPackage == null)) return false;
        Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return false;
        Point size = new Point();
        display.getRealSize(size);
        int startX = x, endX = x, startY = y, endY = y;
        switch (action) {
            case SWIPE_UP: startX = endX = 50; startY = 75; endY = 25; break;
            case SWIPE_DOWN: startX = endX = 50; startY = 25; endY = 75; break;
            case SWIPE_LEFT: startY = endY = 50; startX = 75; endX = 25; break;
            case SWIPE_RIGHT: startY = endY = 50; startX = 25; endX = 75; break;
            default: break;
        }
        startX = (size.x - 1) * startX / 100;
        endX = (size.x - 1) * endX / 100;
        startY = (size.y - 1) * startY / 100;
        endY = (size.y - 1) * endY / 100;
        Rect area = new Rect(Math.min(startX, endX), Math.min(startY, endY),
                Math.max(startX, endX) + 1, Math.max(startY, endY) + 1);
        if (!focusedApp(area, (action == Action.SHUTTER || action == Action.TAP) ? requiredPackage : null)) return false;

        Path path = new Path();
        path.moveTo(startX, startY);
        boolean tap = startX == endX && startY == endY;
        if (!tap) path.lineTo(endX, endY);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, tap ? 65 : 150);
        boolean ok = dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
        if (!ok) {
            Toast.makeText(this, "系统未接受戒指触控", Toast.LENGTH_SHORT).show();
        }
        return ok;
    }

    private boolean unlocked() {
        return getSystemService(PowerManager.class).isInteractive()
                && !getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    @SuppressWarnings("deprecation") // Window and node recycling still applies on older Android releases.
    private boolean focusedApp(Rect area, String requiredPackage) {
        List<AccessibilityWindowInfo> windows = getWindows();
        try {
            // No cached package: evaluate the current input focus and windows above it at dispatch time.
            Rect bounds = new Rect();
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false;
            }
            for (AccessibilityWindowInfo window : windows) {
                window.getBoundsInScreen(bounds);
                if (!window.isFocused()) {
                    if (area != null && Rect.intersects(bounds, area)) return false;
                    continue;
                }
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || window.isInPictureInPictureMode()
                        || (area != null && !bounds.contains(area))) return false;
                AccessibilityNodeInfo root = Build.VERSION.SDK_INT >= 33 ? window.getRoot(0) : window.getRoot();
                if (root == null) return false;
                try {
                    CharSequence name = root.getPackageName();
                    if (name == null) return false;
                    String pkg = name.toString();
                    return (requiredPackage == null || requiredPackage.equals(pkg)) && !isProtectedPackage(pkg);
                } finally {
                    root.recycle();
                }
            }
            return false;
        } finally {
            for (AccessibilityWindowInfo window : windows) window.recycle();
        }
    }

    private static boolean isProtectedPackage(String pkg) {
        return pkg.equals("android") || pkg.equals("com.android.settings")
                || pkg.endsWith(".systemui") || pkg.endsWith(".permissioncontroller")
                || pkg.endsWith(".packageinstaller");
    }
}
