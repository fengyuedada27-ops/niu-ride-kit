// SPDX-License-Identifier: AGPL-3.0-only
import java.util.HexFormat;
import java.util.Locale;

import ridekit.AntProtocol;
import ridekit.LdjnProtocol;
import ridekit.RideSession;

/** All bytes are synthetic. No device connection or input files. */
public class ReadRide {
    public static void main(String[] args) {
        HexFormat hex = HexFormat.of();
        // 16 cells, 52 V, 10 A, one probe. Repeat a constant load for 3.6 seconds.
        byte[] frame = hex.parseHex(
                "7ea1110000840004011000000000000000000000000000000000000000000000"
              + "0000ad0cb70cb20cb20cb20cb20cb20cb20cb20cb20cb20cb20cb20cb20cb20c"
              + "b20c19001c001a00501464004c006200000000000087930300cdb70200000000"
              + "0802000000000000000000000000000000000000000000000000000000000000"
              + "000000000000000000000d8eaa55");
        AntProtocol bms = new AntProtocol();
        RideSession ride = new RideSession(0, 0);
        for (long ms : new long[] {0, 3600}) {
            var battery = bms.append(frame);
            if (battery == null) throw new IllegalStateException("Invalid synthetic BMS frame");
            ride.sample("pack-A", ms, battery.signedWatts(), battery.signedAmps(), battery.soc);
            if (ms == 0) {
                System.out.printf(Locale.ROOT, "BMS   %d%%  %.1f V  %.1f A  %d W  spread %d mV%n",
                        battery.soc, battery.voltage, battery.signedAmps(),
                        battery.signedWatts(), battery.spreadMillivolts);
            }
        }

        var motor = LdjnProtocol.decode(hex.parseHex("04030e0000012c0208006400b40021000096cb"));
        if (motor == null) throw new IllegalStateException("Invalid synthetic LDJN frame");
        System.out.printf(Locale.ROOT, "LDJN  %d rpm  %.2f km/h (reference)%n",
                motor.rpm(), motor.speedKmh());

        var trip = ride.snapshot(3600);
        System.out.printf(Locale.ROOT, "Ride  %.1f s covered  %.2f Wh net%n",
                trip.coveredMillis() / 1000.0, trip.netWh());
    }
}
