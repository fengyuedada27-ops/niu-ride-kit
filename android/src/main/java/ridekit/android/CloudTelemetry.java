// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import org.json.JSONObject;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

/** One cloud refresh. Missing readings are null. No raw responses or identifiers are retained. */
public final class CloudTelemetry {
    public enum Source { VEHICLE, BATTERY, TIRES }

    public static final class Reading<T extends Number> {
        public final T value;
        public final Source source;
        /** Report time in Unix milliseconds, or null if missing or invalid. */
        public final Long reportedAtMillis;
        /** Connection quality only. Always check the report time separately. */
        public final boolean referenceOnly;

        private Reading(T value, Source source, Long at, boolean referenceOnly) {
            this.value = value;
            this.source = source;
            this.reportedAtMillis = at;
            this.referenceOnly = referenceOnly;
        }
    }

    public final Reading<Integer> batteryPercent;
    public final Reading<Double> estimatedRangeKm;
    public final Reading<Double> frontPressureBar, rearPressureBar;
    public final Reading<Double> frontTemperatureC, rearTemperatureC;
    /** Sections that could not be retrieved. A successful section can still omit individual values. */
    public final Set<Source> unavailable;

    CloudTelemetry(JSONObject vehicle, JSONObject battery, JSONObject tires, long now) {
        EnumSet<Source> missing = EnumSet.noneOf(Source.class);
        if (vehicle == null) missing.add(Source.VEHICLE);
        if (battery == null) missing.add(Source.BATTERY);
        if (tires == null) missing.add(Source.TIRES);
        unavailable = Collections.unmodifiableSet(missing);

        Power motor = new Power(vehicle, Source.VEHICLE);
        Power pack = new Power(battery, Source.BATTERY);
        Power charge = chargeSource(motor, pack, now);
        batteryPercent = charge.soc == null ? null : new Reading<>(charge.soc, charge.source, charge.at,
                Boolean.FALSE.equals(pack.connected != null ? pack.connected : motor.connected)
                        || Boolean.FALSE.equals(charge.connected));
        Power range = motor.range != null ? motor : pack;
        estimatedRangeKm = range.range == null ? null : new Reading<>(range.range, range.source, range.at, false);

        Wheel front = new Wheel(vehicle, motor.at, "front", child(tires, "front"));
        Wheel rear = new Wheel(vehicle, motor.at, "back", child(tires, "rear"));
        frontPressureBar = front.pressure;
        frontTemperatureC = front.temperature;
        rearPressureBar = rear.pressure;
        rearTemperatureC = rear.temperature;
    }

    boolean empty() {
        return batteryPercent == null && estimatedRangeKm == null && frontPressureBar == null
                && rearPressureBar == null && frontTemperatureC == null && rearTemperatureC == null;
    }

    private static final class Power {
        final Source source;
        final Long at;
        final Integer soc;
        final Double range;
        final Boolean connected, charging;

        Power(JSONObject report, Source source) {
            this.source = source;
            JSONObject pack = child(child(report, "batteries"), "compartmentA");
            Double percent = nonnegative(pack, "batteryCharging");
            soc = percent != null && percent <= 100 && percent == Math.rint(percent) ? percent.intValue() : null;
            range = nonnegative(report, "estimatedMileage");
            at = time(report, "infoTimestamp");
            connected = flag(pack, "isConnected");
            charging = flag(report, "isCharging");
        }

        boolean fresh(long now) {
            return charging != null && at != null && at <= now + 5_000 && now - at <= 30 * 60_000L;
        }
    }

    // Prefer the battery report, except for a fresh charging update from the vehicle.
    private static Power chargeSource(Power motor, Power pack, long now) {
        if (pack.soc == null) return motor;
        if (motor.soc == null || Boolean.FALSE.equals(pack.connected) || Boolean.FALSE.equals(motor.connected))
            return pack;
        if (motor.fresh(now) && Boolean.TRUE.equals(motor.charging)
                && (!pack.fresh(now) || motor.at >= pack.at)) return motor;
        return pack;
    }

    private static final class Wheel {
        final Reading<Double> pressure, temperature;

        Wheel(JSONObject vehicle, Long vehicleTime, String side, JSONObject sensor) {
            JSONObject summary = child(vehicle, side + "_wheel_status");
            JSONObject status = child(sensor, "status");
            Boolean paired = flag(status, "paired");
            if (Boolean.FALSE.equals(paired != null ? paired : flag(summary, "paired"))) {
                pressure = temperature = null;
                return;
            }
            Long sampleTime = time(sensor, "lastupdate");
            boolean systemOffline = Boolean.FALSE.equals(flag(vehicle, "is_tire_gauge_connected"));
            boolean reference = status == null ? systemOffline || unreliable(summary) : unreliable(status);
            Double degrees = number(sensor, "temperature");
            temperature = degrees == null ? null : new Reading<>(degrees, Source.TIRES, sampleTime, reference);
            Double bar = nonnegative(sensor, "pressure");
            if (bar != null) {
                pressure = new Reading<>(bar, Source.TIRES, sampleTime, reference);
            } else {
                Double fallback = nonnegative(vehicle, side + "_wheel_pressure");
                pressure = fallback == null || Boolean.FALSE.equals(flag(summary, "paired")) ? null
                        : new Reading<>(fallback, Source.VEHICLE, vehicleTime, systemOffline || unreliable(summary));
            }
        }

        private static boolean unreliable(JSONObject status) {
            return !Boolean.TRUE.equals(flag(status, "connected"))
                    || Boolean.TRUE.equals(flag(status, "communication_failure"));
        }
    }

    private static JSONObject child(JSONObject parent, String name) {
        return parent == null ? null : parent.optJSONObject(name);
    }

    private static Boolean flag(JSONObject data, String field) {
        if (data == null) return null;
        String value = data.optString(field);
        if ("1".equals(value) || "true".equalsIgnoreCase(value)) return true;
        if ("0".equals(value) || "false".equalsIgnoreCase(value)) return false;
        return null;
    }

    private static Double number(JSONObject data, String field) {
        if (data == null) return null;
        double value = data.optDouble(field, Double.NaN);
        return Double.isFinite(value) ? value : null;
    }

    private static Double nonnegative(JSONObject data, String field) {
        Double n = number(data, field);
        return n != null && n >= 0 ? n : null;
    }

    private static Long time(JSONObject data, String field) {
        Double t = nonnegative(data, field);
        if (t == null || t != Math.rint(t)) return null;
        long ms = t < 100_000_000_000L ? t.longValue() * 1000 : t.longValue();
        return ms >= 1_262_304_000_000L && ms < 4_102_444_800_000L ? ms : null;
    }
}
