// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import org.json.JSONObject;
import static ridekit.android.CloudTelemetry.Source.*;

/** Run on Android for the platform JSON implementation. Synthetic inputs only. */
public final class CloudTelemetryTest {
    private static final long NOW = 1_901_000_000_000L;

    private static void check(boolean pass, String reason) {
        if (!pass) throw new AssertionError(reason);
    }

    private static JSONObject report(int percent, double range, long timestamp) throws Exception {
        JSONObject pack = new JSONObject().put("batteryCharging", percent).put("isConnected", true);
        return new JSONObject().put("infoTimestamp", timestamp).put("estimatedMileage", range)
                .put("batteries", new JSONObject().put("compartmentA", pack));
    }

    public static void main(String[] args) throws Exception {
        JSONObject vehicle = report(55, 43.5, NOW).put("front_wheel_pressure", 2.1)
                .put("back_wheel_pressure", 2.4).put("back_wheel_status", new JSONObject().put("connected", true));
        JSONObject pack = report(0, 60, NOW - 1000);
        JSONObject online = new JSONObject().put("paired", 1).put("connected", true);
        JSONObject offline = new JSONObject().put("paired", true).put("connected", false);
        JSONObject front = new JSONObject().put("temperature", 0).put("pressure", "2.25")
                .put("lastupdate", NOW / 1000 - 3).put("status", online);
        JSONObject rear = new JSONObject().put("temperature", -3.5).put("status", offline)
                .put("lastupdate", NOW - 8000);
        JSONObject tires = new JSONObject().put("front", front).put("rear", rear);
        CloudTelemetry data = new CloudTelemetry(vehicle, pack, tires, NOW);
        check(data.unavailable.isEmpty() && data.batteryPercent.value == 0
                && data.batteryPercent.source == BATTERY && data.batteryPercent.reportedAtMillis == NOW - 1000,
                "Battery source and zero");
        check(data.estimatedRangeKm.value == 43.5 && data.estimatedRangeKm.source == VEHICLE, "Vehicle range");
        check(data.frontTemperatureC.value == 0 && !data.frontTemperatureC.referenceOnly
                && data.frontPressureBar.value == 2.25 && data.frontPressureBar.reportedAtMillis == NOW - 3000
                && data.frontPressureBar.source == TIRES, "Front sensor");
        check(data.rearTemperatureC.value == -3.5 && data.rearTemperatureC.referenceOnly
                && data.rearTemperatureC.reportedAtMillis == NOW - 8000 && data.rearPressureBar.value == 2.4
                && data.rearPressureBar.source == VEHICLE && data.rearPressureBar.reportedAtMillis == NOW,
                "Independent rear times and pressure fallback");

        vehicle.put("isCharging", true);
        check(new CloudTelemetry(vehicle, pack, tires, NOW).batteryPercent.value == 55, "New charging update");
        check(new CloudTelemetry(vehicle, pack, tires, NOW + 31 * 60_000L).batteryPercent.value == 0, "Stale charge");
        offline.put("paired", false);
        online.put("communication_failure", 1);
        front.put("lastupdate", -1);
        vehicle.put("estimatedMileage", -1);
        data = new CloudTelemetry(vehicle, pack, tires, NOW);
        check(data.rearTemperatureC == null && data.rearPressureBar == null, "Unpaired wheel");
        check(data.frontTemperatureC.referenceOnly && data.frontPressureBar.reportedAtMillis == null, "Bad sensor time");
        check(data.estimatedRangeKm.value == 60 && data.estimatedRangeKm.source == BATTERY, "Backup range");

        data = new CloudTelemetry(vehicle, null, null, NOW);
        check(data.unavailable.contains(TIRES) && data.unavailable.contains(BATTERY)
                && data.batteryPercent.value == 55 && data.frontPressureBar.value == 2.1
                && data.frontTemperatureC == null && data.estimatedRangeKm == null, "Missing sections");
        check(new CloudTelemetry(null, report(100, 0, NOW), null, NOW).estimatedRangeKm.value == 0, "Zero range");
        JSONObject invalid = report(101, -1, NOW);
        check(new CloudTelemetry(null, invalid, null, NOW).empty(), "Out-of-range charge");
        invalid.getJSONObject("batteries").getJSONObject("compartmentA").put("batteryCharging", 1.5);
        front.put("temperature", "NaN").put("pressure", -2);
        check(new CloudTelemetry(null, invalid, tires, NOW).empty(), "Invalid values");
        System.out.println("Cloud telemetry checks passed");
    }
}
