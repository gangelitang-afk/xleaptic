package io.github.xleaptic;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

final class SyncSettings {
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "intervals-automatic";
    private final SharedPreferences device;
    private final SharedPreferences prefs;

    SyncSettings(Context context) {
        device = context.getSharedPreferences("device", Context.MODE_PRIVATE);
        prefs = context.getSharedPreferences("background_sync", Context.MODE_PRIVATE);
    }

    String ring() { return device.getString("address", ""); }

    boolean collects(String ring) {
        return !ring.isEmpty() && ring.equals(ring()) && prefs.getBoolean(ring + ".collect", false);
    }

    boolean enabled(String ring, int target) {
        return collects(ring) && prefs.getBoolean(ring + ".target." + target, false);
    }

    int targets(String ring) {
        return (enabled(ring, RingStore.HEALTH) ? RingStore.HEALTH : 0)
                | (enabled(ring, RingStore.INTERVALS) ? RingStore.INTERVALS : 0)
                | (enabled(ring, RingStore.FEISHU) ? RingStore.FEISHU : 0);
    }

    boolean hasKey(String ring) { return keyToken(ring) != null; }
    String keyToken(String ring) { return prefs.getString(ring + ".secret", null); }
    boolean rejectedKey(String ring) { return prefs.getBoolean(ring + ".keyRejected", false); }

    boolean hasFeishuConfig(String ring) { return feishuToken(ring) != null; }
    String feishuToken(String ring) { return prefs.getString(ring + ".feishuSecret", null); }
    boolean feishuRejected(String ring) { return prefs.getBoolean(ring + ".feishuRejected", false); }
    String lastSleepCardDay(String ring) { return prefs.getString(ring + ".feishuSleepCardDay", ""); }

    synchronized void markSleepCardSent(String ring, String day) {
        prefs.edit().putString(ring + ".feishuSleepCardDay", day).apply();
    }

    synchronized void rejectFeishu(String ring, String token) {
        if (token.equals(feishuToken(ring))) prefs.edit().putBoolean(ring + ".feishuRejected", true).apply();
    }

    synchronized void rejectKey(String ring, String token) {
        if (token.equals(keyToken(ring))) prefs.edit().putBoolean(ring + ".keyRejected", true).apply();
    }

    synchronized void update(String ring, boolean collect, boolean health, boolean intervals, String replacement, boolean forget)
            throws GeneralSecurityException {
        update(ring, collect, health, intervals, replacement, forget, false, "", false);
    }

    synchronized void update(String ring, boolean collect, boolean health, boolean intervals, String replacement, boolean forget,
                             boolean feishu, String feishuJson, boolean forgetFeishu)
            throws GeneralSecurityException {
        SharedPreferences.Editor edit = prefs.edit().putBoolean(ring + ".collect", collect)
                .putBoolean(ring + ".target." + RingStore.HEALTH, collect && health)
                .putBoolean(ring + ".target." + RingStore.INTERVALS, collect && intervals)
                .putBoolean(ring + ".target." + RingStore.FEISHU, collect && feishu);
        if (forget) edit.remove(ring + ".secret").remove(ring + ".keyRejected");
        else if (!replacement.isEmpty()) edit.putString(ring + ".secret", encrypt(ring, replacement)).remove(ring + ".keyRejected");
        if (forgetFeishu) edit.remove(ring + ".feishuSecret").remove(ring + ".feishuRejected");
        else if (!feishuJson.isEmpty()) edit.putString(ring + ".feishuSecret", encrypt(ring, feishuJson)).remove(ring + ".feishuRejected");
        if (!edit.commit()) throw new GeneralSecurityException("无法保存后台同步设置");
    }

    String apiKey(String ring) throws GeneralSecurityException {
        return decryptToken(ring, keyToken(ring), "缺少 API key", "无法读取已保存的 API key");
    }

    FeishuSync.Config feishuConfig(String ring) throws GeneralSecurityException {
        String raw = decryptToken(ring, feishuToken(ring), "缺少飞书配置", "无法读取已保存的飞书配置");
        return FeishuSync.Config.parse(raw);
    }

    private String decryptToken(String ring, String encoded, String missingMsg, String invalidMsg)
            throws GeneralSecurityException {
        if (encoded == null) throw new GeneralSecurityException(missingMsg);
        try {
            byte[] payload = Base64.decode(encoded, Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), new GCMParameterSpec(128, payload, 0, 12));
            cipher.updateAAD(ring.getBytes(StandardCharsets.UTF_8));
            byte[] plain = cipher.doFinal(payload, 12, payload.length - 12);
            try {
                return new String(plain, StandardCharsets.UTF_8);
            } finally {
                Arrays.fill(plain, (byte) 0);
            }
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException(invalidMsg, e);
        }
    }

    private static String encrypt(String ring, String key) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, secretKey());
        cipher.updateAAD(ring.getBytes(StandardCharsets.UTF_8));
        byte[] plain = key.getBytes(StandardCharsets.UTF_8);
        try {
            byte[] iv = cipher.getIV();
            byte[] encrypted = cipher.doFinal(plain);
            byte[] payload = Arrays.copyOf(iv, iv.length + encrypted.length);
            System.arraycopy(encrypted, 0, payload, iv.length, encrypted.length);
            return Base64.encodeToString(payload, Base64.NO_WRAP);
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    private static SecretKey secretKey() throws GeneralSecurityException {
        try {
            KeyStore keyStore = KeyStore.getInstance(KEYSTORE);
            keyStore.load(null);
            KeyStore.Entry entry = keyStore.getEntry(KEY_ALIAS, null);
            if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
            generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
            return generator.generateKey();
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException("无法打开 Android Keystore", e);
        }
    }

    void status(String ring, int target, String message) {
        String key = ring + ".status." + target;
        prefs.edit().putString(key, message).putLong(key + ".time", System.currentTimeMillis()).apply();
    }

    String status(String ring, int target) { return prefs.getString(ring + ".status." + target, "尚无后台结果"); }
    long statusTime(String ring, int target) { return prefs.getLong(ring + ".status." + target + ".time", 0); }

    void collected(String ring, boolean complete, boolean any) {
        long now = System.currentTimeMillis();
        SharedPreferences.Editor edit = device.edit();
        if (complete || any) edit.putLong("sync." + ring, now)
                .putString("result." + ring, complete ? "" : "（部分同步）");
        edit.apply();
    }

    void markCaptureComplete(String ring) {
        device.edit().putLong("complete." + ring, System.currentTimeMillis()).apply();
    }

    long lastComplete(String ring) { return device.getLong("complete." + ring, 0); }
}
