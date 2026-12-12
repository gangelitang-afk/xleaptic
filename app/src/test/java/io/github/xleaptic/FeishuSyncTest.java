package io.github.xleaptic;

import static org.junit.Assert.*;

import org.json.JSONObject;
import org.junit.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Arrays;

import io.github.xleaptic.protocol.Sample;

public class FeishuSyncTest {
    @Test public void parsesAndRejectsConfig() {
        FeishuSync.Config cfg = FeishuSync.Config.parse(
                "{\"app_id\":\"cli_1\",\"app_secret\":\"sec_2\",\"app_token\":\"app_3\",\"table_id\":\"tbl_4\",\"chat_id\":\"oc_5\"}");
        assertEquals("cli_1", cfg.appId);
        assertEquals("sec_2", cfg.appSecret);
        assertEquals("app_3", cfg.appToken);
        assertEquals("tbl_4", cfg.tableId);
        assertEquals("oc_5", cfg.chatId);

        assertThrows(IllegalArgumentException.class, () -> FeishuSync.Config.parse(""));
        assertThrows(IllegalArgumentException.class, () -> FeishuSync.Config.parse("{\"app_id\":\"cli_1\"}"));
        assertThrows(IllegalArgumentException.class, () -> FeishuSync.Config.parse("not-json"));
    }

    @Test public void buildsSummaryBitableFieldsAndCard() throws Exception {
        LocalDate date = LocalDate.of(2026, 12, 12);
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        long t0 = date.atStartOfDay(zone).toInstant().toEpochMilli();
        DayLog day = new DayLog(date, Arrays.asList(
                new Sample(Sample.SLEEP, t0, t0 + 30 * 60_000L, 3, date), // 30m deep
                new Sample(Sample.SLEEP, t0 + 30 * 60_000L, t0 + 90 * 60_000L, 2, date), // 60m light
                new Sample(Sample.SLEEP, t0 + 90 * 60_000L, t0 + 120 * 60_000L, 4, date), // 30m REM
                new Sample(Sample.SLEEP, t0 + 120 * 60_000L, t0 + 130 * 60_000L, 5, date), // 10m awake
                new Sample(Sample.HEART_RATE, t0 + 10 * 60_000L, t0 + 10 * 60_000L, 58),
                new Sample(Sample.HEART_RATE, t0 + 500 * 60_000L, t0 + 500 * 60_000L, 92),
                new Sample(Sample.HRV, t0 + 60 * 60_000L, t0 + 60 * 60_000L, 46),
                new Sample(Sample.STEPS, t0 + 500 * 60_000L, t0 + 515 * 60_000L, 1200),
                new Sample(Sample.SPO2, t0 + 60 * 60_000L, t0 + 60 * 60_000L, 98),
                new Sample(Sample.PRESSURE, t0 + 60 * 60_000L, t0 + 60 * 60_000L, 35),
                new Sample(Sample.TEMPERATURE, t0 + 60 * 60_000L, t0 + 60 * 60_000L, 36.4)
        ));

        JSONObject summary = FeishuSync.summary(day, 58.0, "AA:BB:CC:DD:EE:FF",
                Instant.parse("2026-12-12T00:30:00Z"), zone);
        assertEquals("2026-12-12", summary.getString("date"));
        assertEquals(7200L, summary.getLong("sleepSecs"));
        assertEquals(1800L, summary.getLong("deepSecs"));
        assertEquals(3600L, summary.getLong("lightSecs"));
        assertEquals(1800L, summary.getLong("remSecs"));
        assertEquals(600L, summary.getLong("awakeSecs"));
        assertEquals(58L, summary.getLong("sleepHR"));
        assertEquals(58L, summary.getLong("hrMin"));
        assertEquals(92L, summary.getLong("hrMax"));
        assertEquals(46L, summary.getLong("hrvSDNN"));
        assertEquals(1200L, summary.getLong("steps"));
        assertTrue(FeishuSync.hasUsefulMetrics(summary));

        JSONObject fields = FeishuSync.toBitableFields(summary);
        assertEquals("2026-12-12", fields.getString("日期"));
        assertEquals(120L, fields.getLong("睡眠时长(分)"));
        assertEquals(30L, fields.getLong("深睡(分)"));
        assertEquals(58L, fields.getLong("睡眠心率"));
        assertEquals(1200L, fields.getLong("步数"));
        assertTrue(fields.getString("原始汇总JSON").contains("\"sleepSecs\":7200"));

        JSONObject card = new JSONObject(FeishuSync.buildSleepCardJson(summary));
        String content = card.getJSONArray("elements").getJSONObject(0).getString("content");
        assertTrue(content.contains("2 小时 0 分"));
        assertTrue(content.contains("58 bpm"));
        assertTrue(content.contains("46 ms"));
    }
}
