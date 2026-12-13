package io.github.xleaptic.protocol;

import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/** Streaming decoder for the ring's separate bulk-transfer GATT characteristic. */
public final class SerialHistory {
    private final byte[] header = new byte[6];
    private byte[] pending;
    private int received;

    public List<byte[]> feed(byte[] fragment) {
        List<byte[]> complete = new ArrayList<>();
        int pos = 0;
        while (pos < fragment.length) {
            if (pending == null) {
                if (received == 0 && fragment[pos] != (byte) 0xbc) {
                    pos++;
                    continue;
                }
                int n = Math.min(header.length - received, fragment.length - pos);
                System.arraycopy(fragment, pos, header, received, n);
                pos += n;
                received += n;
                if (received < header.length) break;
                pending = new byte[6 + RingProtocol.le16(header, 2)];
                System.arraycopy(header, 0, pending, 0, header.length);
            }
            int n = Math.min(pending.length - received, fragment.length - pos);
            System.arraycopy(fragment, pos, pending, received, n);
            pos += n;
            received += n;
            if (received == pending.length) {
                byte[] frame = pending;
                pending = null;
                received = 0;
                if (RingProtocol.serialCrc(frame) != RingProtocol.le16(frame, 4))
                    throw new IllegalArgumentException("Serial history CRC mismatch");
                complete.add(frame);
            }
        }
        return complete;
    }

    /** Decodes one complete frame returned by feed(). */
    public static List<Sample> decode(byte[] frame, ZonedDateTime anchor) {
        if (frame.length < 6 || frame[0] != (byte) 0xbc || frame.length != RingProtocol.le16(frame, 2) + 6)
            throw new IllegalArgumentException("Incomplete serial history frame");
        List<Sample> samples = new ArrayList<>();
        if (frame.length == 6) return samples;
        switch (frame[1] & 255) {
            case 39:
            case 62:
                sleep(frame, anchor, samples);
                break;
            case 42:
                if ((frame.length - 6) % 49 != 0) throw new IllegalArgumentException("Truncated SpO2 day");
                for (int p = 6; p < frame.length; p += 49) {
                    LocalDate day = anchor.toLocalDate().minusDays(frame[p] & 255);
                    for (int h = 0; h < 24; h++) {
                        int value = frame[p + 1 + 2 * h] & 255;
                        if (value != 0) point(samples, Sample.SPO2, day, h * 60, value, anchor);
                    }
                }
                break;
            case 37:
                if (frame.length == 7) return samples;
                int interval = frame[7] & 255;
                if (interval == 0 && frame.length > 8) throw new IllegalArgumentException("Missing temperature interval");
                LocalDate day = anchor.toLocalDate().minusDays(frame[6] & 255);
                for (int p = 8; p < frame.length; p++) {
                    int value = frame[p] & 255;
                    int minute = (p - 8) * interval;
                    if (minute >= 1440) break;
                    if (value != 0) point(samples, Sample.TEMPERATURE, day, minute, (value + 200) / 10.0, anchor);
                }
                break;
            default:
                throw new IllegalArgumentException("Unknown serial history action " + (frame[1] & 255));
        }
        return samples;
    }

    private static void point(List<Sample> samples, String metric, LocalDate date, int minute,
                              double value, ZonedDateTime anchor) {
        long time = localMillis(date, minute, anchor);
        if (time <= anchor.toInstant().toEpochMilli()) samples.add(new Sample(metric, time, time, value));
    }

    private static long localMillis(LocalDate date, int minute, ZonedDateTime anchor) {
        return date.atStartOfDay().plusMinutes(minute).atZone(anchor.getZone()).toInstant().toEpochMilli();
    }

    private static void sleep(byte[] frame, ZonedDateTime anchor, List<Sample> samples) {
        // The first payload byte precedes the variable-length day records.
        for (int p = 7; p < frame.length;) {
            if (p + 2 > frame.length) throw new IllegalArgumentException("Truncated sleep day header");
            int length = frame[p + 1] & 255;
            int next = p + 2 + length;
            if (length < 4 || length % 2 != 0 || next > frame.length)
                throw new IllegalArgumentException("Invalid sleep day length");
            LocalDate wakeDate = anchor.toLocalDate().minusDays(frame[p] & 255);
            int startMinute = RingProtocol.le16(frame, p + 2);
            int endMinute = RingProtocol.le16(frame, p + 4);
            if (startMinute >= 1440 || endMinute > 1440) throw new IllegalArgumentException("Invalid sleep window");
            LocalDate startDate = endMinute <= startMinute ? wakeDate.minusDays(1) : wakeDate;
            long start = localMillis(startDate, startMinute, anchor);
            for (int s = p + 6; s < next; s += 2) {
                int stage = frame[s] & 255;
                if (stage < 2 || stage > 5) stage = 0;
                long end = start + (frame[s + 1] & 255) * 60_000L;
                if (end > start && end <= anchor.toInstant().toEpochMilli())
                    samples.add(new Sample(Sample.SLEEP, start, end, stage, wakeDate));
                start = end;
            }
            p = next;
        }
    }
}
