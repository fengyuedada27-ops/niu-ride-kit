// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/** Synthetic inputs only. Run with sh check.sh. */
public final class RideKitTest {
    public static void main(String[] args) {
        modernSplitAndRecovery();
        modernCoalesced();
        legacyChecksum();
        ldjnFrame();
        zeroCrossing();
        sampleBoundaries();
        pauseAndResume();
        System.out.println("7 checks passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void close(double actual, double expected) {
        check(Math.abs(actual - expected) < 1e-9, "Expected " + expected + ", got " + actual);
    }

    // One cell and one unavailable probe, with a positive power magnitude during charging.
    private static byte[] modern(int soc) {
        byte[] bytes = new byte[112];
        var b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        b.put((byte) 0x7e).put((byte) 0xa1).put((byte) 0x11);
        b.put(5, (byte) 102).put(7, (byte) 2).put(8, (byte) 1).put(9, (byte) 1);
        b.putShort(34, (short) 3685).putShort(36, (short) -40);
        b.putShort(42, (short) 369).putShort(44, (short) 10).putShort(46, (short) soc);
        b.putInt(66, 4);
        b.putShort(108, (short) AntProtocol.crc16(bytes, 1, 108));
        b.put(110, (byte) 0xaa).put(111, (byte) 0x55);
        return bytes;
    }

    private static void modernSplitAndRecovery() {
        var decoder = new AntProtocol();
        byte[] frame = modern(0);
        for (int i = 1; i < frame.length; i++) {
            check(decoder.append(Arrays.copyOf(frame, i)) == null, "Partial frame accepted");
            var r = decoder.append(Arrays.copyOfRange(frame, i, frame.length));
            check(r != null && r.soc == 0 && r.cellMillivolts[0] == 3685, "Split at " + i);
            check(r.temperature == null && r.spreadMillivolts == null, "Missing values became zero");
            check(r.signedWatts() == -4 && r.signedAmps() == -1, "Charge sign");
        }
        frame[40] ^= 1;
        check(decoder.append(frame) == null, "Bad CRC accepted");
        check(decoder.append(modern(101)) == null, "Bad SOC accepted");
        check(decoder.append(modern(80)).soc == 80, "Resynchronization failed");
        decoder.append(Arrays.copyOf(frame, 6));
        decoder.reset();
        check(decoder.append(modern(55)).soc == 55, "Reset failed");
    }

    private static void modernCoalesced() {
        List<Integer> soc = new ArrayList<>();
        var decoder = new AntProtocol(new AntProtocol.Diagnostics() {
            @Override public void parsed(String event, String detail) {}
            @Override public void decoded(AntProtocol.Reading reading) { soc.add(reading.soc); }
        });
        var last = decoder.append(ByteBuffer.allocate(224).put(modern(60)).put(modern(61)).array());
        check(last.soc == 61 && soc.equals(List.of(60, 61)), "Coalesced frame order");
    }

    private static void legacyChecksum() {
        byte[] frame = new byte[140];
        var b = ByteBuffer.wrap(frame);
        b.putInt(0, 0xaa55aaff).putShort(4, (short) 74);
        b.putShort(6, (short) 3690).putShort(8, (short) 3710);
        b.putInt(70, -15).put(74, (byte) 82).putInt(111, -11).put(123, (byte) 2);
        int sum = 0;
        for (int i = 4; i < 138; i++) sum += frame[i] & 255;
        b.putShort(138, (short) sum);
        var decoder = new AntProtocol();
        var r = decoder.append(frame);
        check(r.format == AntProtocol.Format.LEGACY && r.soc == 82, "Legacy format");
        close(r.voltage, 7.4);
        close(r.signedAmps(), -1.5);
        check(r.signedWatts() == -11 && r.spreadMillivolts == 20, "Legacy power and cells");
        close(r.cellStats.medianMv(), 3700);
        frame[139] ^= 1;
        check(decoder.append(frame) == null, "Bad legacy checksum accepted");
    }

    private static void ldjnFrame() {
        byte[] frame = HexFormat.of().parseHex("04030e0000012c0208006400b40021000096cb");
        var r = LdjnProtocol.decode(frame);
        check(r.rpm() == 300 && !r.braking() && r.temperature() == 33, "LDJN layout");
        close(r.speedKmh(), 25.551);
        close(r.volts(), 52);
        check(LdjnProtocol.decode(Arrays.copyOf(frame, 18)) == null, "Short frame accepted");
        frame[8] ^= 1;
        check(LdjnProtocol.decode(frame) == null, "Bad LDJN CRC accepted");
        var b = ByteBuffer.wrap(frame);
        b.putShort(3, (short) 2).putShort(5, (short) 0);
        b.putShort(9, (short) -15).putShort(11, (short) -320);
        b.order(ByteOrder.LITTLE_ENDIAN).putShort(17, (short) AntProtocol.crc16(frame, 0, 17));
        r = LdjnProtocol.decode(frame);
        check(r.a103() == 65521 && r.braking() && r.speedKmh() == 0, "Unsigned word or stop");
        close(r.busAmps(), -1.5);
        close(r.phaseAmps(), -32);
        check(new LdjnProtocol.Reading(0, 65535, 0, 0, 0, 0, 0).speedKmh() == null, "Speed limit");
    }

    private static void zeroCrossing() {
        var ride = new RideSession(0, 0);
        ride.sample("A", 0, 1200, 20, 80);
        ride.sample("A", 3000, -1200, -20, 80);
        var trip = ride.snapshot(3000);
        close(trip.dischargedWh(), .25);
        close(trip.chargedWh(), .25);
        close(trip.netWh(), 0);
        close(trip.current().dischargedAh(), 15.0 / 3600);
        close(trip.current().chargedAh(), 15.0 / 3600);
    }

    private static void sampleBoundaries() {
        var ride = new RideSession(0, 0);
        ride.sample("A", 0, 3600, 60, 80);
        check(!ride.sample("A", 0, 0, 0, 0), "Duplicate timestamp accepted");
        ride.sample("A", 5000, 3600, 60, 80);
        check(ride.snapshot(5000).coveredMillis() == 0, "Integrated a 5 s gap");
        check(!ride.sample("B", 5500, 9000, 90, 10) && ride.changedDevice(), "Mixed sources");
        ride.sample("A", 6000, 3600, 60, 80);
        ride.sample("A", 7000, 3600, 60, 79);
        var trip = ride.snapshot(7000);
        check(trip.coveredMillis() == 1000 && trip.peakWatts() == 3600, "Counted missing data");
        close(trip.netWh(), 1);
    }

    private static void pauseAndResume() {
        var ride = new RideSession(10000, 0);
        ride.sample("A", 0, 3600, 60, 80);
        ride.sample("A", 1000, 3600, 60, 80);
        ride.togglePause(1000);
        check(!ride.sample("A", 2000, 9000, 90, 70), "Sampled while paused");
        ride.togglePause(3000);
        ride.sample("A", 3000, -1800, -30, 80);
        ride.sample("A", 4000, -1800, -30, 80);
        var saved = ride.snapshot(4000);
        check(saved.durationMillis() == 2000 && saved.coveredMillis() == 2000, "Pause counted");
        var resumed = RideSession.resume(saved, 14000, "A", 15000, 5000);
        resumed.sample("A", 5000, 3600, 60, 80);
        var trip = resumed.snapshot(5000);
        check(trip.coveredMillis() == 2000, "Integrated across restart");
        close(trip.netWh(), .5);
    }
}
