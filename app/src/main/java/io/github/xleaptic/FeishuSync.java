package io.github.xleaptic;

import android.net.Network;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import javax.net.ssl.HttpsURLConnection;

import io.github.xleaptic.protocol.Sample;

final class FeishuSync {
    private static final String API_BASE = "https://open.feishu.cn/open-apis";
    private static final DateTimeFormatter SYNC_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
    private static final DateTimeFormatter MINUTE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    static final class NocturnalSamples {
        final List<Sample> heartRate;
        final List<Sample> hrv;
        final List<Sample> temperature;
        final List<Sample> spo2;
        final List<Sample> pressure;

        NocturnalSamples(List<Sample> heartRate, List<Sample> hrv, List<Sample> temperature,
                         List<Sample> spo2, List<Sample> pressure) {
            this.heartRate = heartRate;
            this.hrv = hrv;
            this.temperature = temperature;
            this.spo2 = spo2;
            this.pressure = pressure;
        }
    }

    static final class Config {
        final String appId;
        final String appSecret;
        final String appToken;
        final String tableId;
        final String chatId;
        final boolean dailyCard;

        Config(String appId, String appSecret, String appToken, String tableId, String chatId) {
            this(appId, appSecret, appToken, tableId, chatId, false);
        }

        Config(String appId, String appSecret, String appToken, String tableId, String chatId, boolean dailyCard) {
            this.appId = appId;
            this.appSecret = appSecret;
            this.appToken = appToken;
            this.tableId = tableId;
            this.chatId = chatId;
            this.dailyCard = dailyCard;
        }

        static Config parse(String raw) {
            if (raw == null || raw.trim().isEmpty()) throw new IllegalArgumentException("飞书配置不能为空");
            try {
                JSONObject obj = new JSONObject(raw.trim());
                String appId = obj.optString("app_id", "").trim();
                String appSecret = obj.optString("app_secret", "").trim();
                String appToken = obj.optString("app_token", "").trim();
                String tableId = obj.optString("table_id", "").trim();
                String chatId = obj.optString("chat_id", "").trim();
                boolean dailyCard = obj.optBoolean("daily_card", false);
                if (appId.isEmpty() || appSecret.isEmpty() || appToken.isEmpty()
                        || tableId.isEmpty() || chatId.isEmpty()) {
                    throw new IllegalArgumentException("配置缺少必要字段（app_id / app_secret / app_token / table_id / chat_id）");
                }
                return new Config(appId, appSecret, appToken, tableId, chatId, dailyCard);
            } catch (JSONException e) {
                throw new IllegalArgumentException("飞书配置 JSON 格式无效");
            }
        }

        String toJsonString() {
            try {
                JSONObject obj = new JSONObject()
                        .put("app_id", appId)
                        .put("app_secret", appSecret)
                        .put("app_token", appToken)
                        .put("table_id", tableId)
                        .put("chat_id", chatId);
                if (dailyCard) obj.put("daily_card", true);
                return obj.toString();
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static final class ApiException extends IOException {
        final int httpStatus;
        final int apiCode;

        ApiException(int httpStatus, int apiCode, String message) {
            super(message);
            this.httpStatus = httpStatus;
            this.apiCode = apiCode;
        }

        boolean isAuthError() {
            return httpStatus == 401 || httpStatus == 403
                    || apiCode == 99991663 || apiCode == 99991664
                    || apiCode == 10003 || apiCode == 10014;
        }

        boolean isRetryable() {
            return !isAuthError() && (httpStatus == 408 || httpStatus == 429 || httpStatus >= 500 || httpStatus == 0);
        }
    }

    static JSONObject summary(DayLog day, Double sleepingHeartRate, String ring) throws JSONException {
        return summary(day, sleepingHeartRate, null, ring, Instant.now(), ZoneId.systemDefault());
    }

    static JSONObject summary(DayLog day, Double sleepingHeartRate, NocturnalSamples nocturnal, String ring)
            throws JSONException {
        return summary(day, sleepingHeartRate, nocturnal, ring, Instant.now(), ZoneId.systemDefault());
    }

    static JSONObject summary(DayLog day, Double sleepingHeartRate, String ring,
                              Instant now, ZoneId zone) throws JSONException {
        return summary(day, sleepingHeartRate, null, ring, now, zone);
    }

    static JSONObject summary(DayLog day, Double sleepingHeartRate, NocturnalSamples nocturnal, String ring,
                              Instant now, ZoneId zone) throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("schemaVersion", 2);
        obj.put("date", day.date.toString());
        if (ring != null && !ring.isEmpty()) obj.put("ring", ring);

        Long sleepSecs = day.sleepingSeconds();
        if (sleepSecs != null) obj.put("sleepSecs", sleepSecs);

        List<Sample> sleep = day.get(Sample.SLEEP);
        long winStart = 0L;
        long winEnd = 0L;
        boolean hasSleepWindow = !sleep.isEmpty();
        if (hasSleepWindow) {
            winStart = sleep.get(0).startMillis;
            winEnd = sleep.get(sleep.size() - 1).endMillis;
            long spanMs = Math.max(0L, winEnd - winStart);
            long midMs = winStart + spanMs / 2L;
            long dayMidnightMs = day.date.atStartOfDay(zone).toInstant().toEpochMilli();

            obj.put("sleepStartMs", winStart);
            obj.put("sleepEndMs", winEnd);
            obj.put("sleepStartAt", MINUTE_TIME.format(Instant.ofEpochMilli(winStart).atZone(zone)));
            obj.put("sleepEndAt", MINUTE_TIME.format(Instant.ofEpochMilli(winEnd).atZone(zone)));
            obj.put("sleepSpanSecs", spanMs / 1000L);
            obj.put("sleepMidpointMin", round1((midMs - dayMidnightMs) / 60_000.0));
            if (sleepSecs != null && spanMs > 0L) {
                obj.put("sleepMaintEffPct", round1((sleepSecs * 100_000.0) / spanMs));
            }

            long lightMs = 0, deepMs = 0, remMs = 0, awakeMs = 0;
            long firstHalfDeepMs = 0, secondHalfRemMs = 0;
            long longestAwakeMs = 0;
            long currentAwakeRunMs = 0;
            int awakeEpisodes = 0;
            int awakenings5m = 0;
            JSONArray segments = new JSONArray();

            for (Sample s : sleep) {
                long dur = Math.max(0L, s.endMillis - s.startMillis);
                int stage = (int) s.value;
                long offsetMin = Math.round((s.startMillis - winStart) / 60_000.0);
                long durMin = Math.round(dur / 60_000.0);
                if (durMin > 0L) {
                    segments.put(new JSONArray().put(stage).put(offsetMin).put(durMin));
                }
                if (stage == 5) {
                    awakeMs += dur;
                    if (currentAwakeRunMs == 0L) awakeEpisodes++;
                    currentAwakeRunMs += dur;
                    if (currentAwakeRunMs > longestAwakeMs) longestAwakeMs = currentAwakeRunMs;
                } else {
                    if (currentAwakeRunMs >= 5 * 60_000L) awakenings5m++;
                    currentAwakeRunMs = 0L;
                    switch (stage) {
                        case 2: lightMs += dur; break;
                        case 3:
                            deepMs += dur;
                            firstHalfDeepMs += overlapMs(s.startMillis, s.endMillis, winStart, midMs);
                            break;
                        case 4:
                            remMs += dur;
                            secondHalfRemMs += overlapMs(s.startMillis, s.endMillis, midMs, winEnd);
                            break;
                        default: break;
                    }
                }
            }
            if (currentAwakeRunMs >= 5 * 60_000L) awakenings5m++;

            obj.put("deepSecs", deepMs / 1000L);
            obj.put("lightSecs", lightMs / 1000L);
            obj.put("remSecs", remMs / 1000L);
            obj.put("awakeSecs", awakeMs / 1000L);
            obj.put("awakeEpisodes", awakeEpisodes);
            obj.put("awakeningsCount", awakenings5m);
            obj.put("longestAwakeSecs", longestAwakeMs / 1000L);
            if (deepMs > 0L) obj.put("firstHalfDeepPct", round1((firstHalfDeepMs * 100.0) / deepMs));
            if (remMs > 0L) obj.put("secondHalfRemPct", round1((secondHalfRemMs * 100.0) / remMs));
            obj.put("sleepSegments", segments);
        }

        if (sleepingHeartRate != null) {
            obj.put("sleepHR", Math.round(sleepingHeartRate));
            obj.put("sleepHrAvg", round1(sleepingHeartRate));
        }

        if (hasSleepWindow && nocturnal != null) {
            populateNocturnalMetrics(obj, sleep, winStart, winEnd, nocturnal, sleepingHeartRate, zone);
        }

        List<Sample> hr = day.get(Sample.HEART_RATE);
        if (!hr.isEmpty()) {
            double min = Double.MAX_VALUE, max = 0, sum = 0;
            double daySum = 0;
            int dayCount = 0;
            for (Sample s : hr) {
                min = Math.min(min, s.value);
                max = Math.max(max, s.value);
                sum += s.value;
                if (!hasSleepWindow || s.startMillis < winStart || s.startMillis > winEnd) {
                    daySum += s.value;
                    dayCount++;
                }
            }
            obj.put("hrCount", hr.size());
            obj.put("hrMin", Math.round(min));
            obj.put("hrMax", Math.round(max));
            obj.put("hrAvg", round1(sum / hr.size()));
            if (dayCount > 0) {
                obj.put("dayHrCount", dayCount);
                obj.put("dayHrAvg", round1(daySum / dayCount));
            }
        }

        Double hrv = day.mean(Sample.HRV);
        if (hrv != null) obj.put("hrvSDNN", Math.round(hrv));

        Long steps = day.steps();
        if (steps != null) obj.put("steps", steps);

        List<Sample> spo2 = day.get(Sample.SPO2);
        if (!spo2.isEmpty()) {
            double min = Double.MAX_VALUE, sum = 0;
            for (Sample s : spo2) {
                min = Math.min(min, s.value);
                sum += s.value;
            }
            obj.put("spo2Avg", round1(sum / spo2.size()));
            obj.put("spo2Min", Math.round(min));
        }

        Double pressure = day.mean(Sample.PRESSURE);
        if (pressure != null) obj.put("pressureAvg", round1(pressure));

        Double temp = day.mean(Sample.TEMPERATURE);
        if (temp != null) obj.put("tempAvg", round1(temp));

        obj.put("syncedAt", SYNC_TIME.format(now.atZone(zone)));
        return obj;
    }

    private static void populateNocturnalMetrics(JSONObject obj, List<Sample> sleep, long winStart, long winEnd,
                                                 NocturnalSamples nocturnal, Double sleepingHeartRate, ZoneId zone)
            throws JSONException {
        long spanMs = Math.max(1L, winEnd - winStart);

        if (nocturnal.heartRate != null && !nocturnal.heartRate.isEmpty()) {
            double min = Double.MAX_VALUE, max = 0, sum = 0;
            long nadirMs = -1L;
            int count = 0;
            int stageIdx = 0;
            for (Sample h : nocturnal.heartRate) {
                while (stageIdx < sleep.size() && sleep.get(stageIdx).endMillis <= h.startMillis) stageIdx++;
                boolean awake = stageIdx < sleep.size()
                        && sleep.get(stageIdx).startMillis <= h.startMillis
                        && (int) sleep.get(stageIdx).value == 5;
                if (awake) continue;
                count++;
                sum += h.value;
                if (h.value < min) {
                    min = h.value;
                    nadirMs = h.startMillis;
                }
                if (h.value > max) max = h.value;
            }
            if (count > 0) {
                double avg = sleepingHeartRate != null ? sleepingHeartRate : (sum / count);
                int spikeCount = 0;
                stageIdx = 0;
                for (Sample h : nocturnal.heartRate) {
                    while (stageIdx < sleep.size() && sleep.get(stageIdx).endMillis <= h.startMillis) stageIdx++;
                    boolean awake = stageIdx < sleep.size()
                            && sleep.get(stageIdx).startMillis <= h.startMillis
                            && (int) sleep.get(stageIdx).value == 5;
                    if (!awake && h.value >= avg + 12.0) spikeCount++;
                }
                obj.put("sleepHrCount", count);
                obj.put("sleepHrMin", Math.round(min));
                obj.put("sleepHrMax", Math.round(max));
                obj.put("sleepHrSpikeCount", spikeCount);
                if (nadirMs >= 0L) {
                    obj.put("sleepHrNadirAt", MINUTE_TIME.format(Instant.ofEpochMilli(nadirMs).atZone(zone)));
                    obj.put("sleepHrNadirPct", round1(((nadirMs - winStart) * 100.0) / spanMs));
                }
            }
        }

        if (nocturnal.hrv != null && !nocturnal.hrv.isEmpty()) {
            double min = Double.MAX_VALUE, max = 0, sum = 0;
            for (Sample s : nocturnal.hrv) {
                min = Math.min(min, s.value);
                max = Math.max(max, s.value);
                sum += s.value;
            }
            obj.put("sleepHrvCount", nocturnal.hrv.size());
            obj.put("sleepHrvAvg", round1(sum / nocturnal.hrv.size()));
            obj.put("sleepHrvMin", Math.round(min));
            obj.put("sleepHrvMax", Math.round(max));
        }

        if (nocturnal.temperature != null && !nocturnal.temperature.isEmpty()) {
            double min = Double.MAX_VALUE, max = 0, sum = 0;
            for (Sample s : nocturnal.temperature) {
                min = Math.min(min, s.value);
                max = Math.max(max, s.value);
                sum += s.value;
            }
            obj.put("sleepTempCount", nocturnal.temperature.size());
            obj.put("sleepTempAvg", round1(sum / nocturnal.temperature.size()));
            obj.put("sleepTempMin", round1(min));
            obj.put("sleepTempMax", round1(max));
        }

        if (nocturnal.spo2 != null && !nocturnal.spo2.isEmpty()) {
            double min = Double.MAX_VALUE, sum = 0;
            int lowCount = 0;
            for (Sample s : nocturnal.spo2) {
                min = Math.min(min, s.value);
                sum += s.value;
                if (s.value <= 92.0) lowCount++;
            }
            obj.put("sleepSpo2Count", nocturnal.spo2.size());
            obj.put("sleepSpo2Avg", round1(sum / nocturnal.spo2.size()));
            obj.put("sleepSpo2Min", Math.round(min));
            obj.put("sleepSpo2LowCount", lowCount);
        }

        if (nocturnal.pressure != null && !nocturnal.pressure.isEmpty()) {
            double sum = 0;
            for (Sample s : nocturnal.pressure) sum += s.value;
            obj.put("sleepPressureCount", nocturnal.pressure.size());
            obj.put("sleepPressureAvg", round1(sum / nocturnal.pressure.size()));
        }
    }

    private static long overlapMs(long aStart, long aEnd, long bStart, long bEnd) {
        long start = Math.max(aStart, bStart);
        long end = Math.min(aEnd, bEnd);
        return Math.max(0L, end - start);
    }

    static boolean hasUsefulMetrics(JSONObject summary) {
        return summary.has("sleepSecs") || summary.has("hrCount") || summary.has("hrvSDNN")
                || summary.has("steps") || summary.has("spo2Avg")
                || summary.has("pressureAvg") || summary.has("tempAvg");
    }

    static JSONObject toBitableFields(JSONObject summary) throws JSONException {
        JSONObject fields = new JSONObject();
        fields.put("日期", summary.getString("date"));
        if (summary.has("ring")) fields.put("戒指地址", summary.getString("ring"));
        putRoundedMinutes(fields, "睡眠时长(分)", summary, "sleepSecs");
        putRoundedMinutes(fields, "深睡(分)", summary, "deepSecs");
        putRoundedMinutes(fields, "浅睡(分)", summary, "lightSecs");
        putRoundedMinutes(fields, "REM(分)", summary, "remSecs");
        putRoundedMinutes(fields, "清醒(分)", summary, "awakeSecs");
        copyIfPresent(fields, "睡眠心率", summary, "sleepHR");
        copyIfPresent(fields, "心率最低", summary, "hrMin");
        copyIfPresent(fields, "心率最高", summary, "hrMax");
        copyIfPresent(fields, "心率均值", summary, "hrAvg");
        copyIfPresent(fields, "HRV均值", summary, "hrvSDNN");
        copyIfPresent(fields, "步数", summary, "steps");
        copyIfPresent(fields, "血氧均值", summary, "spo2Avg");
        copyIfPresent(fields, "压力均值", summary, "pressureAvg");
        copyIfPresent(fields, "温度均值", summary, "tempAvg");
        if (summary.has("syncedAt")) fields.put("同步时间", summary.getString("syncedAt"));
        fields.put("原始汇总JSON", summary.toString());
        return fields;
    }

    static String buildSleepCardJson(JSONObject summary) throws JSONException {
        String date = summary.getString("date");
        String shortDate = date.length() >= 10 ? date.substring(5).replace('-', '/') : date;
        StringBuilder md = new StringBuilder();

        if (summary.has("sleepSecs")) {
            long mins = Math.round(summary.getLong("sleepSecs") / 60.0);
            md.append("**睡眠时长**：").append(mins / 60).append(" 小时 ").append(mins % 60).append(" 分");
            if (summary.has("deepSecs")) {
                md.append("（深睡 ").append(Math.round(summary.getLong("deepSecs") / 60.0))
                        .append(" 分 / 浅睡 ").append(Math.round(summary.optLong("lightSecs", 0) / 60.0))
                        .append(" 分 / REM ").append(Math.round(summary.optLong("remSecs", 0) / 60.0)).append(" 分）");
            }
            md.append("\n");
        }
        if (summary.has("sleepHR")) {
            md.append("**睡眠平均心率**：").append(summary.getLong("sleepHR")).append(" bpm\n");
        }
        if (summary.has("hrMin") && summary.has("hrMax")) {
            md.append("**全天心率**：").append(summary.getLong("hrMin"))
                    .append(" – ").append(summary.getLong("hrMax")).append(" bpm");
            if (summary.has("hrAvg")) md.append("（均值 ").append(summary.get("hrAvg")).append("）");
            md.append("\n");
        }
        if (summary.has("hrvSDNN")) {
            md.append("**HRV (SDNN)**：").append(summary.getLong("hrvSDNN")).append(" ms\n");
        }
        if (summary.has("spo2Avg")) {
            md.append("**血氧**：").append(summary.get("spo2Avg")).append("%");
            if (summary.has("spo2Min")) md.append("（最低 ").append(summary.getLong("spo2Min")).append("%）");
            md.append("\n");
        }
        if (summary.has("tempAvg")) {
            md.append("**体温均值**：").append(summary.get("tempAvg")).append(" °C\n");
        }
        if (summary.has("steps")) {
            md.append("**步数**：").append(summary.getLong("steps")).append(" 步\n");
        }
        if (md.length() == 0) {
            md.append("今日暂无有效体征记录。\n");
        }
        if (summary.has("syncedAt")) {
            md.append("\n*同步时间：").append(summary.getString("syncedAt")).append(" · 已写入飞书台账*");
        }

        JSONObject card = new JSONObject();
        card.put("config", new JSONObject().put("wide_screen_mode", true));
        card.put("header", new JSONObject()
                .put("template", "turquoise")
                .put("title", new JSONObject().put("tag", "plain_text").put("content", "🌙 戒指睡眠与体征 · " + shortDate)));
        card.put("elements", new JSONArray()
                .put(new JSONObject().put("tag", "markdown").put("content", md.toString().trim())));
        return card.toString();
    }

    static void syncDay(JSONObject summary, Config config, boolean sendCard, Network network)
            throws IOException, JSONException {
        String token = fetchTenantToken(config, network);
        String date = summary.getString("date");
        String existingId = findRecordId(config, token, date, network);
        JSONObject payload = new JSONObject().put("fields", toBitableFields(summary));
        String baseUrl = API_BASE + "/bitable/v1/apps/" + encode(config.appToken)
                + "/tables/" + encode(config.tableId) + "/records";
        if (existingId != null) {
            requestJson("PUT", baseUrl + "/" + encode(existingId), token, payload, network);
        } else {
            requestJson("POST", baseUrl, token, payload, network);
        }
        if (sendCard) {
            JSONObject msg = new JSONObject()
                    .put("receive_id", config.chatId)
                    .put("msg_type", "interactive")
                    .put("content", buildSleepCardJson(summary));
            requestJson("POST", API_BASE + "/im/v1/messages?receive_id_type=chat_id", token, msg, network);
        }
    }

    private static String fetchTenantToken(Config config, Network network) throws IOException, JSONException {
        JSONObject body = new JSONObject()
                .put("app_id", config.appId)
                .put("app_secret", config.appSecret);
        JSONObject res = requestJson("POST", API_BASE + "/auth/v3/tenant_access_token/internal", null, body, network);
        String token = res.optString("tenant_access_token", "");
        if (token.isEmpty()) throw new ApiException(200, res.optInt("code", -1), "未返回 tenant_access_token");
        return token;
    }

    private static String findRecordId(Config config, String token, String date, Network network)
            throws IOException, JSONException {
        String pageToken = null;
        for (int page = 0; page < 20; page++) {
            String url = API_BASE + "/bitable/v1/apps/" + encode(config.appToken)
                    + "/tables/" + encode(config.tableId) + "/records?page_size=100";
            if (pageToken != null && !pageToken.isEmpty()) {
                url += "&page_token=" + encode(pageToken);
            }
            JSONObject res = requestJson("GET", url, token, null, network);
            JSONObject data = res.optJSONObject("data");
            if (data == null) return null;
            JSONArray items = data.optJSONArray("items");
            if (items != null) {
                for (int i = 0; i < items.length(); i++) {
                    JSONObject item = items.getJSONObject(i);
                    JSONObject fields = item.optJSONObject("fields");
                    if (fields != null && date.equals(extractTextField(fields.opt("日期")))) {
                        return item.optString("record_id", null);
                    }
                }
            }
            if (!data.optBoolean("has_more", false)) break;
            pageToken = data.optString("page_token", "");
        }
        return null;
    }

    private static String extractTextField(Object raw) {
        if (raw == null) return "";
        if (raw instanceof String) return ((String) raw).trim();
        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject seg = arr.optJSONObject(i);
                if (seg != null) sb.append(seg.optString("text", ""));
            }
            return sb.toString().trim();
        }
        return raw.toString().trim();
    }

    private static JSONObject requestJson(String method, String urlStr, String bearerToken,
                                          JSONObject jsonBody, Network network) throws IOException, JSONException {
        URL url = new URL(urlStr);
        HttpsURLConnection conn = (HttpsURLConnection) (network == null ? url.openConnection() : network.openConnection(url));
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestMethod(method);
            conn.setRequestProperty("Accept", "application/json");
            if (bearerToken != null) conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            if (jsonBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] body = jsonBody.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body);
                }
            }
            int status = conn.getResponseCode();
            InputStream is = status >= 200 && status < 400 ? conn.getInputStream() : conn.getErrorStream();
            String raw = readAll(is);
            JSONObject parsed = raw.trim().startsWith("{") ? new JSONObject(raw) : new JSONObject();
            int code = parsed.optInt("code", -1);
            if (status < 200 || status >= 300 || (parsed.has("code") && code != 0)) {
                String msg = parsed.optString("msg", "HTTP " + status);
                throw new ApiException(status, code, "飞书接口错误（" + status + "/" + code + "）：" + msg);
            }
            return parsed;
        } finally {
            conn.disconnect();
        }
    }

    private static String readAll(InputStream is) throws IOException {
        if (is == null) return "";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) != -1) baos.write(buf, 0, n);
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static void putRoundedMinutes(JSONObject fields, String key, JSONObject src, String srcKey)
            throws JSONException {
        if (src.has(srcKey)) fields.put(key, Math.round(src.getLong(srcKey) / 60.0));
    }

    private static void copyIfPresent(JSONObject fields, String key, JSONObject src, String srcKey)
            throws JSONException {
        if (src.has(srcKey)) fields.put(key, src.get(srcKey));
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
