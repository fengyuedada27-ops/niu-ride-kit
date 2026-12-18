// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import java.util.Arrays;

public final class BleTelemetryTest {
    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    private static byte[] frame(int op, int... data) {
        byte[] wire = new byte[data.length + 7];
        wire[0] = 90;
        wire[1] = (byte) 165;
        wire[3] = (byte) (data.length + 3);
        wire[4] = (byte) op;
        for (int i = 0; i < data.length; i++) wire[5 + i] = (byte) (51 + data[i]);
        for (int i = 0; i < wire.length - 2; i++) wire[wire.length - 2] += wire[i];
        wire[wire.length - 1] = (byte) 150;
        return wire;
    }

    private static void ordered() {
        var read = new BleTelemetry.Read();
        check(Arrays.equals(read.plainRequest(), frame(1, 16, 0, 1, 16, 0, 2, 16, 0, 6)), "Dashboard request");
        read.plainReply(frame(129, 3, 0, 54));
        check(Arrays.equals(read.plainRequest(), frame(1, 65, 0, 15, 65, 0, 16, 65, 0, 19, 65, 0, 20)), "Wheel request");
        read.plainReply(frame(129, 0, 230, 0, 1, 10, -4));
        check(Arrays.equals(read.plainRequest(), frame(1, 49, 0, 28)), "BMS request");
        read.plainReply(frame(129, 255));
        BleTelemetry result = read.result();
        check(result.gearRaw == 3 && result.speedRaw == 0, "Dashboard values");
        check(result.dashboardPercent() == 54 && result.bmsSocRaw == 255 && result.bmsPercent() == null, "SOC");
        check(result.frontPressureRaw == 230 && result.frontTemperatureRaw == 0
                && result.rearPressureRaw == 266 && result.rearTemperatureRaw == -4, "Wheel byte order and sign");
    }

    private static void refusals() {
        var read = new BleTelemetry.Read();
        read.plainReply(frame(193));
        check(Arrays.equals(read.plainRequest(), frame(1, 16, 0, 1)), "Split on rejection");
        read.plainReply(frame(193));
        check(Arrays.equals(read.plainRequest(), frame(1, 16, 0, 2, 16, 0, 6)), "Remaining fields");
        read.plainReply(frame(129, 31, 0));
        for (int i = 0; i < 7; i++) read.plainReply(frame(193));
        read.plainReply(frame(129, 100));
        BleTelemetry result = read.result();
        check(result.gearRaw == null && result.speedRaw == 31 && result.frontPressureRaw == null
                && result.rearTemperatureRaw == null && result.dashboardPercent() == 0 && result.bmsPercent() == 100,
                "Refused fields must not replace zero or shift later replies");
    }

    private static void malformed() {
        var read = new BleTelemetry.Read();
        byte[] corrupt = frame(129, 1, 2, 3);
        corrupt[5]++;
        for (byte[] bad : new byte[][]{corrupt, frame(129, 1), frame(129, new int[18]),
                frame(130, 1, 2, 3), new byte[0]}) {
            try {
                read.plainReply(bad);
                throw new AssertionError("Bad reply accepted");
            } catch (IllegalArgumentException expected) {
                check(Arrays.equals(read.plainRequest(), frame(1, 16, 0, 1, 16, 0, 2, 16, 0, 6)), "Unexpected advance");
            }
        }
    }

    public static void main(String[] args) {
        ordered();
        refusals();
        malformed();
        System.out.println("Fixed telemetry reads, decoding and refusal checks passed");
    }
}
