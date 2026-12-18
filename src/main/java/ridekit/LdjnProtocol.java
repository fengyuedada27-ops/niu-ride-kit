// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

/** Decodes the seven-word LDJN telemetry response. No connection or polling. */
public final class LdjnProtocol {
    private static final double MAX_SPEED_MPS = 55.0;

    private LdjnProtocol() {}

    // Preserve all seven unsigned wire words for diagnostics. Both currents use two's complement.
    public record Reading(int a100, int a101, int a102, int a103, int a104, int a105, int a106) {
        static final int VOLTAGE_DIVISOR = 10, BUS_DIVISOR = 10, PHASE_DIVISOR = 10;
        static final double KMH_PER_RPM = 0.08517;
        public boolean braking() { return (a100 & 0x02) != 0; }
        public int rpm() { return a101; }
        /** Reference calibration only (0.08517 km/h per rpm). Returns null above 198 km/h. */
        public Double speedKmh() {
            double kmh = rpm() * KMH_PER_RPM;
            return kmh <= MAX_SPEED_MPS * 3.6 ? kmh : null;
        }
        public double volts() { return (double)a102 / VOLTAGE_DIVISOR; }
        public double busAmps() { return (short)a103 / (double)BUS_DIVISOR; }
        public double phaseAmps() { return (short)a104 / (double)PHASE_DIVISOR; }
        public int temperature() { return a105; }
    }

    /** Returns null for incomplete frames, unrelated headers or a bad CRC. */
    public static Reading decode(byte[] frame) {
        if (frame == null || frame.length != 19 || frame[0] != 4 || frame[1] != 3 || frame[2] != 14
                || AntProtocol.crc16(frame, 0, frame.length) != 0) return null;
        return new Reading(word(frame, 3), word(frame, 5), word(frame, 7), word(frame, 9),
                word(frame, 11), word(frame, 13), word(frame, 15));
    }

    private static int word(byte[] frame, int index) {
        return (frame[index] & 255) << 8 | (frame[index + 1] & 255);
    }
}
