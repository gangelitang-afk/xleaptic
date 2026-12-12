package io.github.xleaptic;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.widget.Toast;

import io.github.xleaptic.ble.RingClient;
import io.github.xleaptic.protocol.Gesture;

final class GestureActions {
    enum Action {
        NONE("不执行动作"), PLAY("播放 / 暂停"), NEXT("下一首"), PREVIOUS("上一首"),
        LOUDER("增大媒体音量"), QUIETER("减小媒体音量"), SOUND("让手机响一声"),
        VIBRATE_RING("让戒指震动"), SYNC("同步今天"), LAUNCH("打开指定应用"), BROADCAST("通知自动化应用"),
        SHUTTER("相机快门"), TAP("点按屏幕"), SWIPE_UP("向上滑屏"), SWIPE_DOWN("向下滑屏"),
        SWIPE_LEFT("向左滑屏"), SWIPE_RIGHT("向右滑屏"), VOICE_RECORDER("一键录音（拉起录音机）");

        final String label;
        Action(String label) { this.label = label; }
    }

    static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("gesture_actions", Context.MODE_PRIVATE);
    }

    static boolean enabled(SharedPreferences prefs, String address) {
        return prefs.getBoolean(address + ".enabled", false);
    }

    static Action action(SharedPreferences prefs, String key) {
        return Action.valueOf(prefs.getString(key, Action.NONE.name()));
    }

    static void run(Context context, RingClient ring, boolean ready, RingControlService service,
                    Activity foreground, String address, Gesture gesture) {
        SharedPreferences prefs = preferences(context);
        String key = address + "." + gesture;
        Action selected = action(prefs, key);
        String arg = prefs.getString(key + ".argument", null);
        try {
            switch (selected) {
                case NONE: break;
                case PLAY: media(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); break;
                case NEXT: media(context, KeyEvent.KEYCODE_MEDIA_NEXT); break;
                case PREVIOUS: media(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS); break;
                case LOUDER: case QUIETER:
                    context.getSystemService(AudioManager.class).adjustStreamVolume(AudioManager.STREAM_MUSIC,
                            selected == Action.LOUDER ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                            AudioManager.FLAG_SHOW_UI);
                    break;
                case SOUND:
                    ToneGenerator tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 80);
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 600);
                    new Handler(Looper.getMainLooper()).postDelayed(tone::release, 700);
                    break;
                case VIBRATE_RING: case SYNC:
                    if (!ready) Toast.makeText(context, "戒指正忙，请稍后再试", Toast.LENGTH_SHORT).show();
                    else if (selected == Action.SYNC) ring.sync(1);
                    else ring.findRing();
                    break;
                case LAUNCH:
                    boolean canLaunchFromUi = foreground != null && foreground.hasWindowFocus();
                    if (!canLaunchFromUi && service == null) {
                        Toast.makeText(context, "请返回 " + context.getString(R.string.app_name)
                                        + " 或开启 " + context.getString(R.string.ring_control_label),
                                Toast.LENGTH_SHORT).show();
                        break;
                    }
                    Intent launch = arg == null ? null : context.getPackageManager().getLaunchIntentForPackage(arg);
                    if (launch == null) Toast.makeText(context, "找不到所选应用", Toast.LENGTH_SHORT).show();
                    else if (canLaunchFromUi) foreground.startActivity(launch);
                    else service.openApp(launch);
                    break;
                case BROADCAST:
                    if (arg != null) context.sendBroadcast(new Intent("io.github.xleaptic.action.RING_GESTURE")
                            .setPackage(arg).putExtra("gesture", gesture.name()));
                    break;
                case SHUTTER: case TAP: case SWIPE_UP: case SWIPE_DOWN: case SWIPE_LEFT: case SWIPE_RIGHT:
                    if (service != null) service.touch(selected, arg, prefs.getInt(key + ".x", 50), prefs.getInt(key + ".y", 50));
                    else if (foreground != null) Toast.makeText(context,
                            "请先在系统设置中开启 " + context.getString(R.string.ring_control_label),
                            Toast.LENGTH_SHORT).show();
                    break;
                case VOICE_RECORDER:
                    if (service == null) {
                        Toast.makeText(context,
                                "请先在系统设置中开启 " + context.getString(R.string.ring_control_label),
                                Toast.LENGTH_SHORT).show();
                        break;
                    }
                    Intent rec = arg == null ? null : context.getPackageManager().getLaunchIntentForPackage(arg);
                    service.launchAndRecord(arg, rec, prefs.getInt(key + ".x", 50), prefs.getInt(key + ".y", 86),
                            () -> { if (ready) ring.findRing(); });
                    break;
            }
        } catch (RuntimeException e) {
            Toast.makeText(context, "手势动作失败 · " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private static void media(Context context, int key) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        long now = SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0));
        audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, key, 0));
    }
}
