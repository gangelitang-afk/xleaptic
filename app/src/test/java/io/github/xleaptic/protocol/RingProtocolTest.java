package io.github.xleaptic.protocol;

import static org.junit.Assert.*;

import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

public class RingProtocolTest {
    private static final ZonedDateTime ANCHOR = ZonedDateTime.parse("2026-12-03T12:34:56+08:00[Asia/Shanghai]");

    @Test public void encodesWallClockAndDeviceEpoch() {
        byte[] clock = RingProtocol.clock(ANCHOR);
        assertArrayEquals(new byte[]{1, 0x26, 0x12, 3, 0x12, 0x34, 0x56, 0}, Arrays.copyOf(clock, 8));
        assertEquals((byte) 0xd8, clock[15]);
        byte[] hr = RingProtocol.historyRequest(21, ANCHOR.toLocalDate(), 1);
        assertArrayEquals(new byte[]{21, (byte) 0x80, 0x5f, 0x0f, 0x6b}, Arrays.copyOf(hr, 5));
        assertArrayEquals(new byte[]{(byte) 0xbc, 39, 2, 0, (byte) 0xc2, 0x40, 7, 1}, RingProtocol.serialRequest(39, 7));
    }

    @Test public void singleRepliesFilterCorruptionAndSeparateDeviceErrors() {
        byte[] battery = RingProtocol.command(3, 76, 1);
        assertEquals(76, RingProtocol.battery(battery));
        assertEquals(-1, RingProtocol.errorCode(battery));
        battery[4] ^= 1;
        assertFalse(RingProtocol.matches(battery, 3));
        byte[] error = RingProtocol.command(0x83, 6);
        assertTrue(RingProtocol.matches(error, 3));
        assertEquals(6, RingProtocol.errorCode(error));
        assertEquals(4660, RingProtocol.todaySteps(RingProtocol.command(72, 0, 0x12, 0x34)));
    }

    @Test public void heartRateAnchorsToFirstDeviceTimeAndFinishesOnFirstDataPage() {
        HistoryReply hr = new HistoryReply(21, 1, ANCHOR);
        assertFalse(hr.accept(RingProtocol.command(21, 0, 2, 10)));
        // 00:20 in the ring's local-wall-clock epoch.
        assertTrue(hr.accept(RingProtocol.command(21, 1, 0x30, 0x64, 0x0f, 0x6b, 67, 0, 71)));
        assertEquals(2, hr.samples.size());
        assertSample(hr.samples.get(0), Sample.HEART_RATE, 1, 20, 67);
        assertSample(hr.samples.get(1), Sample.HEART_RATE, 1, 40, 71);
    }

    @Test public void missingPageCannotShiftSamplesOntoEarlierTimes() {
        HistoryReply pressure = new HistoryReply(55, 0, ANCHOR);
        pressure.accept(RingProtocol.command(55, 0, 4, 5));
        pressure.accept(RingProtocol.command(55, 1, 0, 30));
        assertThrows(IllegalArgumentException.class, () -> pressure.accept(RingProtocol.command(55, 3, 60)));
        assertTrue(pressure.samples.isEmpty());
    }

    @Test public void pressureExcludesMissingSlotsAndFutureSamples() {
        HistoryReply pressure = new HistoryReply(55, 0, ANCHOR.withHour(1).withMinute(0));
        pressure.accept(RingProtocol.command(55, 0, 2, 30));
        assertTrue(pressure.accept(RingProtocol.command(55, 1, 0, 31, 0, 32, 33)));
        assertEquals(2, pressure.samples.size());
        assertSample(pressure.samples.get(1), Sample.PRESSURE, 0, 60, 32);
    }

    @Test public void hrvPairsCarryAcrossPacketAndRespectInterval() {
        HistoryReply hrv = new HistoryReply(57, 1, ANCHOR);
        hrv.accept(RingProtocol.command(57, 0, 4, 5, 1));
        hrv.accept(RingProtocol.command(57, 1, 1, 52, 0, 0, 53));
        hrv.accept(RingProtocol.command(57, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 43));
        assertTrue(hrv.accept(RingProtocol.command(57, 3, 0)));
        assertEquals(3, hrv.samples.size());
        assertSample(hrv.samples.get(2), Sample.HRV, 1, 60, 43);
    }

    @Test public void hrvAlsoSupportsSingleByteFormat() {
        HistoryReply hrv = new HistoryReply(57, 1, ANCHOR);
        hrv.accept(RingProtocol.command(57, 0, 2, 30, 1));
        hrv.accept(RingProtocol.command(57, 1, 1, 49, 50, 51, 52));
        assertEquals(4, hrv.samples.size());
        assertSample(hrv.samples.get(3), Sample.HRV, 1, 90, 52);
    }

    @Test public void stepSegmentsUseLittleEndianCountsAndSumRepeatedIntervals() {
        HistoryReply steps = new HistoryReply(67, 1, ANCHOR);
        steps.accept(RingProtocol.command(67, 0xf0, 0, 1));
        steps.accept(RingProtocol.command(67, 0x26, 0x12, 0x02, 3, 0, 2, 0, 0, 0x0a, 1));
        assertTrue(steps.accept(RingProtocol.command(67, 0x26, 0x12, 0x02, 3, 1, 2, 0, 0, 2, 0)));
        assertEquals(1, steps.samples.size());
        Sample slot = steps.samples.get(0);
        assertSample(slot, Sample.STEPS, 1, 45, 268);
        assertEquals(15 * 60_000L, slot.endMillis - slot.startMillis);
    }

    @Test public void serialFramesSurviveFragmentedHeaderAndMarkerInBody() {
        byte[] temperature = RingProtocol.envelope(37, new byte[]{1, 30, (byte) 0xbc, 0, (byte) 145});
        byte[] oxygenDay = new byte[49];
        oxygenDay[0] = 2;
        oxygenDay[3] = 97;
        oxygenDay[4] = 98;
        byte[] oxygen = RingProtocol.envelope(42, oxygenDay);
        SerialHistory serial = new SerialHistory();
        assertTrue(serial.feed(Arrays.copyOf(temperature, 2)).isEmpty());
        assertTrue(serial.feed(Arrays.copyOfRange(temperature, 2, 8)).isEmpty());
        byte[] tail = new byte[temperature.length - 8 + oxygen.length];
        System.arraycopy(temperature, 8, tail, 0, temperature.length - 8);
        System.arraycopy(oxygen, 0, tail, temperature.length - 8, oxygen.length);
        List<byte[]> frames = serial.feed(tail);
        assertEquals(2, frames.size());
        List<Sample> temps = SerialHistory.decode(frames.get(0), ANCHOR);
        assertEquals(2, temps.size());
        assertSample(temps.get(0), Sample.TEMPERATURE, 1, 0, 38.8);
        assertSample(temps.get(1), Sample.TEMPERATURE, 1, 60, 34.5);
        List<Sample> oxygenSamples = SerialHistory.decode(frames.get(1), ANCHOR);
        assertEquals(1, oxygenSamples.size());
        assertSample(oxygenSamples.get(0), Sample.SPO2, 2, 60, 97);
        temperature[4] ^= 1;
        assertThrows(IllegalArgumentException.class, () -> serial.feed(temperature));
    }

    @Test public void sleepAndNapRetainOvernightWakeDateAndStageDurations() {
        for (int action : new int[]{39, 62}) {
            // 23:55 yesterday to 00:05 today (dayIndex=0 means wakeDate=today).
            byte[] payload = {1, 0, 8, (byte) 0x9b, 5, 5, 0, 3, 4, 2, 6};
            List<Sample> stages = SerialHistory.decode(RingProtocol.envelope(action, payload), ANCHOR);
            assertEquals(2, stages.size());
            assertSample(stages.get(0), Sample.SLEEP, 1, 1435, 3);
            assertEquals(stages.get(0).endMillis, stages.get(1).startMillis);
            assertEquals(6 * 60_000L, stages.get(1).endMillis - stages.get(1).startMillis);
            assertEquals(ANCHOR.toLocalDate(), stages.get(0).wakeDate);
            assertEquals(ANCHOR.toLocalDate(), stages.get(1).wakeDate);

            // dayIndex=1 overnight sleep maps to yesterday's wakeDate (2 days ago 23:55 -> yesterday 00:05).
            byte[] yesterdayPayload = {1, 1, 8, (byte) 0x9b, 5, 5, 0, 3, 4, 2, 6};
            List<Sample> prev = SerialHistory.decode(RingProtocol.envelope(action, yesterdayPayload), ANCHOR);
            assertEquals(2, prev.size());
            assertSample(prev.get(0), Sample.SLEEP, 2, 1435, 3);
            assertEquals(ANCHOR.toLocalDate().minusDays(1), prev.get(0).wakeDate);
        }
    }

    @Test public void decodesCapturedRt08lrOvernightSleepFrame() {
        ZonedDateTime morning = ZonedDateTime.parse("2026-12-13T08:40:00+08:00[Asia/Shanghai]");
        byte[] payload = {
                0x01, 0x00, 0x30, (byte) 0x88, 0x05, (byte) 0xd6, 0x01,
                0x02, 0x15, 0x03, 0x21, 0x02, 0x14, 0x04, 0x0d, 0x02, 0x18, 0x03, 0x10,
                0x02, 0x13, 0x04, 0x11, 0x02, 0x0c, 0x03, 0x12, 0x02, 0x18, 0x04, 0x17,
                0x02, 0x3a, 0x03, 0x09, 0x02, 0x2e, 0x04, 0x15, 0x05, 0x0f, 0x02, 0x32,
                0x03, 0x0e, 0x02, 0x11, 0x04, 0x12, 0x02, 0x06
        };
        List<Sample> stages = SerialHistory.decode(RingProtocol.envelope(39, payload), morning);
        assertEquals(22, stages.size());
        long expectedStart = morning.toLocalDate().minusDays(1).atStartOfDay(morning.getZone())
                .plusMinutes(23 * 60 + 36).toInstant().toEpochMilli();
        long expectedEnd = morning.toLocalDate().atStartOfDay(morning.getZone())
                .plusMinutes(7 * 60 + 50).toInstant().toEpochMilli();
        assertEquals(expectedStart, stages.get(0).startMillis);
        assertEquals(expectedEnd, stages.get(stages.size() - 1).endMillis);
        assertEquals(morning.toLocalDate(), stages.get(0).wakeDate);
        long sleepingSecs = 0;
        for (Sample s : stages) {
            if ((int) s.value != 5) sleepingSecs += (s.endMillis - s.startMillis) / 1000L;
        }
        assertEquals(479L * 60L, sleepingSecs);
    }

    private static void assertSample(Sample sample, String metric, int dayOffset, int minute, double value) {
        long time = ANCHOR.toLocalDate().minusDays(dayOffset).atStartOfDay(ANCHOR.getZone())
                .plusMinutes(minute).toInstant().toEpochMilli();
        assertEquals(metric, sample.metric);
        assertEquals(time, sample.startMillis);
        assertEquals(value, sample.value, 0.0001);
    }
}
