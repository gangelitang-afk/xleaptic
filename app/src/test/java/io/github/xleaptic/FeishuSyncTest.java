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
        assertFalse(cfg.dailyCard);

        FeishuSync.Config cfgWithCard = FeishuSync.Config.parse(
                "{\"app_id\":\"cli_1\",\"app_secret\":\"sec_2\",\"app_token\":\"app_3\",\"table_id\":\"tbl_4\",\"chat_id\":\"oc_5\",\"daily_card\":true}");
        assertTrue(cfgWithCard.dailyCard);
        assertTrue(cfgWithCard.toJsonString().contains("\"daily_card\":true"));

        assertThrows(IllegalArgumentException.class, () -> FeishuSync.Config.parse(""));
        assertThrows(IllegalArgumentException.class, () -> FeishuSync.Config.parse("{\"app_id\":\"cli_1\"}"));
        assertThrows(IllegalArgumentException.class, () -> FeishuSync.Config.parse("not-json"));
    }

    @Test public void buildsPurifiedNocturnalSummaryCrossMidnight() throws Exception {
        LocalDate wakeDate = LocalDate.of(2026, 12, 13);
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        long midnight = wakeDate.atStartOfDay(zone).toInstant().toEpochMilli();
        long winStart = midnight - 30 * 60_000L; // 23:30 prev night
        long min = 60_000L;

        // Total span: 23:30 -> 07:30 (480m). Midpoint = 03:30 (+210m from midnight)
        DayLog day = new DayLog(wakeDate, Arrays.asList(
                new Sample(Sample.SLEEP, winStart, winStart + 120 * min, 3, wakeDate),             // 23:30-01:30 deep (120m, all first half)
                new Sample(Sample.SLEEP, winStart + 120 * min, winStart + 130 * min, 5, wakeDate), // 01:30-01:40 awake (10m >= 5m)
                new Sample(Sample.SLEEP, winStart + 130 * min, winStart + 360 * min, 2, wakeDate), // 01:40-05:30 light (230m)
                new Sample(Sample.SLEEP, winStart + 360 * min, winStart + 363 * min, 5, wakeDate), // 05:30-05:33 brief awake (3m < 5m)
                new Sample(Sample.SLEEP, winStart + 363 * min, winStart + 480 * min, 4, wakeDate), // 05:33-07:30 REM (117m, all second half)
                new Sample(Sample.HEART_RATE, midnight + 600 * min, midnight + 600 * min, 85),     // 10:00 daytime HR
                new Sample(Sample.HEART_RATE, midnight + 660 * min, midnight + 660 * min, 75),     // 11:00 daytime HR
                new Sample(Sample.HRV, midnight + 600 * min, midnight + 600 * min, 30),            // daytime HRV
                new Sample(Sample.TEMPERATURE, midnight + 600 * min, midnight + 600 * min, 36.1)   // daytime temp
        ));

        FeishuSync.NocturnalSamples nocturnal = new FeishuSync.NocturnalSamples(
                Arrays.asList(
                        new Sample(Sample.HEART_RATE, winStart + 60 * min, winStart + 60 * min, 60),  // 00:30 asleep
                        new Sample(Sample.HEART_RATE, winStart + 125 * min, winStart + 125 * min, 88),// 01:35 awake -> excluded
                        new Sample(Sample.HEART_RATE, winStart + 240 * min, winStart + 240 * min, 52),// 03:30 nadir (50.0%)
                        new Sample(Sample.HEART_RATE, winStart + 420 * min, winStart + 420 * min, 74) // 06:30 spike (>=62+12)
                ),
                Arrays.asList(
                        new Sample(Sample.HRV, winStart + 60 * min, winStart + 60 * min, 55),
                        new Sample(Sample.HRV, winStart + 240 * min, winStart + 240 * min, 65)
                ),
                Arrays.asList(
                        new Sample(Sample.TEMPERATURE, winStart + 60 * min, winStart + 60 * min, 36.5),
                        new Sample(Sample.TEMPERATURE, winStart + 240 * min, winStart + 240 * min, 36.7)
                ),
                Arrays.asList(
                        new Sample(Sample.SPO2, winStart + 60 * min, winStart + 60 * min, 98),
                        new Sample(Sample.SPO2, winStart + 180 * min, winStart + 180 * min, 91)
                ),
                Arrays.asList(
                        new Sample(Sample.PRESSURE, winStart + 120 * min, winStart + 120 * min, 24)
                )
        );

        JSONObject summary = FeishuSync.summary(day, 62.0, nocturnal, "30:35:41:31:97:04",
                Instant.parse("2026-12-13T01:00:00Z"), zone);
        assertEquals(2, summary.getInt("schemaVersion"));
        assertEquals("2026-12-12 23:30", summary.getString("sleepStartAt"));
        assertEquals("2026-12-13 07:30", summary.getString("sleepEndAt"));
        assertEquals(210.0, summary.getDouble("sleepMidpointMin"), 0.1);
        assertEquals(1, summary.getInt("awakeningsCount"));
        assertEquals(2, summary.getInt("awakeEpisodes"));
        assertEquals(600L, summary.getLong("longestAwakeSecs"));
        assertEquals(100.0, summary.getDouble("firstHalfDeepPct"), 0.1);
        assertEquals(100.0, summary.getDouble("secondHalfRemPct"), 0.1);
        assertEquals(5, summary.getJSONArray("sleepSegments").length());

        assertEquals(52L, summary.getLong("sleepHrMin"));
        assertEquals("2026-12-13 03:30", summary.getString("sleepHrNadirAt"));
        assertEquals(50.0, summary.getDouble("sleepHrNadirPct"), 0.1);
        assertEquals(1, summary.getInt("sleepHrSpikeCount"));
        assertEquals(60.0, summary.getDouble("sleepHrvAvg"), 0.1);
        assertEquals(36.6, summary.getDouble("sleepTempAvg"), 0.1);
        assertEquals(91L, summary.getLong("sleepSpo2Min"));
        assertEquals(1, summary.getInt("sleepSpo2LowCount"));
        assertEquals(24.0, summary.getDouble("sleepPressureAvg"), 0.1);
        assertEquals(80.0, summary.getDouble("dayHrAvg"), 0.1);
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
