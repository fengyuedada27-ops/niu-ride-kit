// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

/**
 * Stateful decoder for one ANT BMS notification stream. This Java adaptation of
 * maibms (MIT) and esphome-ant-bms (Apache-2.0) omits queries and transport.
 * See THIRD_PARTY_NOTICES.md for sources and changes. Use one instance per stream.
 */
public final class AntProtocol {
    private static final int LEGACY_SIZE = 140;
    private static final int INVALID = -1;
    private static final int INCOMPLETE = 0;

    public enum Format { MODERN, LEGACY }

    public enum Flow { CHARGING, DISCHARGING, IDLE, STANDBY, FAULT }

    public record Capacity(Integer soh, Double nominalAh, double remainingAh, double cycledAh,
                    Double chargedAh, Double dischargedAh, long runtimeSeconds,
                    Long chargedSeconds, Long dischargedSeconds, Integer chemistry) {}

    public record Status(int chargeMos, int dischargeMos, int balancing, Long protection, Long warning) {}

    public record Temperatures(Integer[] probes, Integer mos, Integer balancer) {}

    public record CellStats(int lowest, int highest, int valid, double averageMv, double deviationMv, double medianMv) {
        static CellStats from(int[] cells) {
            int low = -1, high = -1, count = 0, sum = 0;
            int[] ordered = new int[cells.length];
            for (int i = 0; i < cells.length; i++) {
                int mv = cells[i];
                if (mv <= 0) continue;
                if (low < 0 || mv < cells[low]) low = i;
                if (high < 0 || mv > cells[high]) high = i;
                ordered[count++] = mv;
                sum += mv;
            }
            if (count == 0) return null;
            double mean = (double) sum / count;
            double squared = 0;
            for (int i = 0; i < count; i++) squared += (ordered[i] - mean) * (ordered[i] - mean);
            java.util.Arrays.sort(ordered, 0, count);
            double median = (ordered[(count - 1) / 2] + ordered[count / 2]) / 2.0;
            return new CellStats(low, high, count, mean, Math.sqrt(squared / count), median);
        }
    }

    /** Arrays belong to this reading. Cell indices are zero-based. */
    public static final class Reading {
        public final Format format;
        public final int soc;
        public final int powerWatts;
        public final double voltage;
        public final double current;
        public final Integer temperature;
        public final int[] cellMillivolts;
        public final Integer spreadMillivolts;
        public final Flow flow;
        public final Capacity capacity;
        public final Status status;
        public final Temperatures temperatures;
        public final CellStats cellStats;
        public final int[] cellFlags;

        /** Discharge is positive. An explicit direction overrides the wire sign. */
        public long signedWatts() {
            long watts = powerWatts;
            return switch (flow) {
                case CHARGING -> -Math.abs(watts);
                case DISCHARGING -> Math.abs(watts);
                default -> watts;
            };
        }

        public double signedAmps() {
            if (current == 0) return 0;
            if (flow == Flow.CHARGING) return -Math.abs(current);
            if (flow == Flow.DISCHARGING) return Math.abs(current);
            return current;
        }

        Reading(Format format, int soc, int powerWatts, double voltage, double current,
                        int[] cellMillivolts, int[] cellFlags, Flow flow, Capacity capacity,
                        Status status, Temperatures temperatures) {
            this.format = format;
            this.soc = soc;
            this.powerWatts = powerWatts;
            this.voltage = voltage;
            this.current = current;
            this.cellMillivolts = cellMillivolts;
            this.cellFlags = cellFlags;
            this.flow = flow;
            this.capacity = capacity;
            this.status = status;
            this.temperatures = temperatures;

            Integer hottest = null;
            for (Integer probe : temperatures.probes()) {
                if (probe != null && (hottest == null || probe > hottest)) hottest = probe;
            }
            temperature = hottest;

            cellStats = CellStats.from(cellMillivolts);
            spreadMillivolts = cellStats != null && cellStats.valid() >= 2
                    ? cellMillivolts[cellStats.highest()] - cellMillivolts[cellStats.lowest()] : null;
        }
    }

    private final byte[] buffer = new byte[1024];
    public interface Diagnostics {
        void parsed(String event, String detail);
        void decoded(Reading reading);
    }
    private final Diagnostics diagnostics;
    private int size;

    public AntProtocol() { this(null); }
    public AntProtocol(Diagnostics diagnostics) { this.diagnostics = diagnostics; }

    /** Discard any partial frame when a stream ends. */
    public void reset() {
        size = 0;
    }

    /**
     * Accepts one notification (up to 1024 bytes). Returns the last complete
     * valid reading, or null. Use Diagnostics.decoded to receive every reading.
     */
    public Reading append(byte[] notification) {
        int received = Math.min(notification.length, buffer.length);
        if (received > buffer.length - size || notification.length > received) {
            note("overflow", "old_buffer=" + size + " incoming=" + notification.length + " retained=" + received);
            reset();
        }
        System.arraycopy(notification, notification.length - received, buffer, size, received);
        size += received;

        Reading latest = null;
        int start = 0;
        int skipped = 0;
        while (start < size) {
            int lead = u8(buffer, start);
            int end;
            if (lead == 0x7e) {
                end = modernEnd(start);
            } else if (lead == 0xaa) {
                end = legacyEnd(start);
            } else {
                skipped++;
                start++;
                continue;
            }

            if (end == INCOMPLETE) break;
            if (end == INVALID) {
                skipped++;
                start++;
                continue;
            }
            Reading candidate = lead == 0x7e ? modernReading(start) : legacyReading(start);
            if (candidate != null) {
                latest = candidate;
                if (diagnostics != null) {
                    note("frame_ok", "protocol=" + candidate.format + " bytes=" + (end - start));
                    diagnostics.decoded(candidate);
                }
            }
            start = end;
        }

        size -= start;
        if (size > 0 && start > 0) System.arraycopy(buffer, start, buffer, 0, size);
        if (skipped > 0) note("resync", "skipped=" + skipped + " buffered=" + size);
        if (size > 0) note("partial", "buffered=" + size + " next=" + Integer.toHexString(u8(buffer, 0)));
        return latest;
    }

    private void note(String event, String detail) {
        if (diagnostics != null) diagnostics.parsed(event, detail);
    }

    private int invalid(String detail) { note("reject", detail); return INVALID; }

    private int modernEnd(int start) {
        if (size - start < 6) return INCOMPLETE;
        int addr = u8(buffer, start + 1);
        if ((addr != 0xa1 && addr != 0xc1) || u8(buffer, start + 2) != 0x11
                || u16le(buffer, start + 3) != 0 || u8(buffer, start + 5) < 100) {
            return invalid("modern_header address=" + addr + " type=" + u8(buffer, start + 2)
                    + " index=" + u16le(buffer, start + 3) + " length=" + u8(buffer, start + 5));
        }

        int crc = start + 6 + u8(buffer, start + 5);
        if (size - crc < 2) return INCOMPLETE;
        int expected = crc16(buffer, start + 1, crc);
        int wire = u16le(buffer, crc);
        if (expected != wire) return invalid("modern_crc calculated=" + expected + " wire=" + wire);

        int next = crc + 2;
        while (size - next >= 2) {
            int marker = u8(buffer, next);
            if (marker == 0xaa && u8(buffer, next + 1) == 0x55) return next + 2;
            if (marker != 0xfe && marker != 0xff) return invalid("modern_tail marker=" + marker);
            if (size - next < 4) return INCOMPLETE;

            int segmentCrc = next + 4 + u8(buffer, next + 3);
            if (size - segmentCrc < 2) return INCOMPLETE;
            expected = crc16(buffer, next, segmentCrc);
            wire = u16le(buffer, segmentCrc);
            if (expected != wire) return invalid("extension_crc calculated=" + expected + " wire=" + wire);
            next = segmentCrc + 2;
        }
        return INCOMPLETE;
    }

    private int legacyEnd(int start) {
        if (size - start < 4) return INCOMPLETE;
        if (u8(buffer, start + 1) != 0x55 || u8(buffer, start + 2) != 0xaa
                || u8(buffer, start + 3) != 0xff) return invalid("legacy_header");
        if (size - start < LEGACY_SIZE) return INCOMPLETE;

        int checksumOffset = start + LEGACY_SIZE - 2;
        int sum = 0;
        for (int i = start + 4; i < checksumOffset; i++) sum += u8(buffer, i);
        int wire = u16be(buffer, checksumOffset);
        return (sum & 0xffff) == wire ? start + LEGACY_SIZE : invalid("legacy_checksum calculated=" + (sum & 0xffff) + " wire=" + wire);
    }

    private Reading modernReading(int start) {
        int data = start + 6;
        int length = u8(buffer, start + 5);
        int cells = u8(buffer, data + 3);
        int sensors = u8(buffer, data + 2);
        int core = data + 28 + 2 * (cells + sensors);
        if (cells == 0 || cells > 64 || sensors > 16 || core + 70 > data + length) {
            note("reject", "modern_layout cells=" + cells + " probes=" + sensors + " payload_bytes=" + length);
            return null;
        }

        int soc = u16le(buffer, core + 8);
        double voltage = u16le(buffer, core + 4) / 100.0;
        if (soc > 100 || voltage <= 0) {
            note("reject", "modern_values soc=" + soc + " pack_v=" + voltage);
            return null;
        }

        int[] cellMv = new int[cells];
        int[] cellFlags = new int[cells];
        for (int i = 0; i < cells; i++) {
            int raw = u16le(buffer, data + 28 + 2 * i);
            cellMv[i] = raw & 0x1fff;
            cellFlags[i] = raw >>> 13;
        }

        Integer[] temperatures = new Integer[sensors];
        int probes = data + 28 + 2 * cells;
        for (int i = 0; i < sensors; i++) {
            temperatures[i] = temperature(u16le(buffer, probes + 2 * i));
        }

        int end = data + length;
        int soh = u16le(buffer, core + 10);
        Capacity capacity = new Capacity(soh <= 100 ? soh : null, nominalAh(u32le(buffer, core + 16)),
                u32le(buffer, core + 20) / 1_000_000.0, u32le(buffer, core + 24) / 1_000.0,
                u32le(buffer, core + 66) / 1_000.0, u32le(buffer, core + 62) / 1_000.0,
                u32le(buffer, core + 32), optionalCounter(core + 74, end), optionalCounter(core + 70, end),
                u16le(buffer, core + 60));
        Status status = new Status(u8(buffer, core + 13), u8(buffer, core + 12), u8(buffer, core + 14),
                bits64le(buffer, data + 4), bits64le(buffer, data + 12));
        Temperatures thermal = new Temperatures(temperatures, temperature(u16le(buffer, core)),
                temperature(u16le(buffer, core + 2)));
        int state = u8(buffer, data + 1);
        int power = i32le(buffer, core + 28);
        double current = (short) u16le(buffer, core + 6) / 10.0;
        Flow flow = switch (state) {
            case 1 -> Flow.IDLE;
            case 2 -> Flow.CHARGING;
            case 3 -> Flow.STANDBY;
            case 4 -> Flow.DISCHARGING;
            case 5 -> Flow.FAULT;
            default -> signFlow(power);
        };
        return new Reading(Format.MODERN, soc, power, voltage, current, cellMv, cellFlags, flow,
                capacity, status, thermal);
    }

    private Reading legacyReading(int start) {
        int cells = u8(buffer, start + 123);
        int soc = u8(buffer, start + 74);
        double voltage = u16be(buffer, start + 4) / 10.0;
        if (cells == 0 || cells > 32 || soc > 100 || voltage <= 0) {
            note("reject", "legacy_values cells=" + cells + " soc=" + soc + " pack_v=" + voltage);
            return null;
        }

        int[] cellMv = new int[cells];
        for (int i = 0; i < cells; i++) cellMv[i] = u16be(buffer, start + 6 + 2 * i);
        Integer[] probes = new Integer[6];
        for (int i = 0; i < probes.length; i++) {
            probes[i] = temperature(u16be(buffer, start + 91 + 2 * i));
        }
        Capacity capacity = new Capacity(null, nominalAh(u32be(buffer, start + 75)),
                u32be(buffer, start + 79) / 1_000_000.0, u32be(buffer, start + 83) / 1_000.0,
                null, null, u32be(buffer, start + 87), null, null, null);
        Status status = new Status(u8(buffer, start + 103), u8(buffer, start + 104),
                u8(buffer, start + 105), null, null);
        double current = i32be(buffer, start + 70) / 10.0;
        int power = i32be(buffer, start + 111);
        return new Reading(Format.LEGACY, soc, power, voltage, current, cellMv, null, signFlow(power),
                capacity, status, new Temperatures(probes, null, null));
    }

    private static Flow signFlow(int signedPower) {
        if (signedPower < 0) return Flow.CHARGING;
        return signedPower > 0 ? Flow.DISCHARGING : Flow.IDLE;
    }

    private static Integer temperature(int raw) {
        int value = (short) raw;
        return value == -40 || value < -50 || value > 150 ? null : value;
    }

    private static Double nominalAh(long raw) {
        return raw == 0 ? null : raw / 1_000_000.0;
    }

    private Long optionalCounter(int offset, int end) {
        return offset + 4 <= end ? u32le(buffer, offset) : null;
    }

    static int crc16(byte[] bytes, int from, int until) {
        int crc = 0xffff;
        for (int i = from; i < until; i++) {
            crc ^= u8(bytes, i);
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) == 0 ? crc >>> 1 : (crc >>> 1) ^ 0xa001;
            }
        }
        return crc;
    }

    private static int u8(byte[] data, int offset) {
        return data[offset] & 0xff;
    }

    private static int u16le(byte[] data, int offset) {
        return u8(data, offset) | (u8(data, offset + 1) << 8);
    }

    private static int u16be(byte[] data, int offset) {
        return (u8(data, offset) << 8) | u8(data, offset + 1);
    }

    private static int i32le(byte[] data, int offset) {
        return u16le(data, offset) | (u16le(data, offset + 2) << 16);
    }

    private static int i32be(byte[] data, int offset) {
        return (u16be(data, offset) << 16) | u16be(data, offset + 2);
    }

    private static long u32le(byte[] data, int offset) {
        return Integer.toUnsignedLong(i32le(data, offset));
    }

    private static long u32be(byte[] data, int offset) {
        return Integer.toUnsignedLong(i32be(data, offset));
    }

    private static long bits64le(byte[] data, int offset) {
        return u32le(data, offset) | (u32le(data, offset + 4) << 32);
    }
}
