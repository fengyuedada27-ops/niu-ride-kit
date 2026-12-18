// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

/** One ride. Integrates only the intervals covered by consecutive BMS samples. */
public final class RideSession {
    private static final long GAP_MS = 5_000;
    private static final double MILLIS_PER_HOUR = 3_600_000.0;

    public record Current(double dischargedAh, double chargedAh, double peakDischargeAmps) {}
    public record Extrema(Double minVoltage, Double maxVoltage, Integer temperatureRise, Integer maxSpread, Double altitudeChange) {}
    public record Summary(long startedAt, long durationMillis, long coveredMillis, double dischargedWh,
                   double chargedWh, long peakWatts, Integer startSoc, Integer endSoc, Current current, Extrema extrema) {
        public double netWh() { return dischargedWh - chargedWh; }
    }

    private final long startedAt;
    private final long startedElapsed;
    private String device;
    private boolean changedDevice;
    private long previousElapsed = -1;
    private long pauseStart = -1, pausedMillis;
    private long previousWatts;
    private double previousAmps;
    private long coveredMillis;
    private double wattMillisOut;
    private double wattMillisIn;
    private double ampMillisOut;
    private double ampMillisIn;
    private long peakWatts;
    private double peakAmps;
    private Integer startSoc;
    private Integer endSoc;
    private Double minVoltage;
    private Double maxVoltage;
    private Integer firstTemperature;
    private Integer temperatureRise;
    private Integer maxSpread;
    private Double firstAltitude;
    private Double altitudeChange;
    private boolean resumed;

    /** Wall time and a monotonic time baseline, both in milliseconds. */
    public RideSession(long startedAt, long startedElapsed) {
        this.startedAt = startedAt;
        this.startedElapsed = startedElapsed;
    }

    /** Continue a saved trip without filling in energy during the missing interval. */
    public static RideSession resume(Summary saved, long endedAt, String device, long nowWall, long nowElapsed) {
        RideSession session = new RideSession(saved.startedAt(), nowElapsed - (nowWall - saved.startedAt()));
        session.device = device;
        session.pausedMillis = Math.max(0, endedAt - saved.startedAt() - saved.durationMillis());
        session.coveredMillis = saved.coveredMillis();
        session.wattMillisOut = saved.dischargedWh() * MILLIS_PER_HOUR;
        session.wattMillisIn = saved.chargedWh() * MILLIS_PER_HOUR;
        session.peakWatts = saved.peakWatts();
        session.startSoc = saved.startSoc();
        session.endSoc = saved.endSoc();
        if (saved.current() != null) {
            session.ampMillisOut = saved.current().dischargedAh() * MILLIS_PER_HOUR;
            session.ampMillisIn = saved.current().chargedAh() * MILLIS_PER_HOUR;
            session.peakAmps = saved.current().peakDischargeAmps();
        }
        if (saved.extrema() != null) {
            session.minVoltage = saved.extrema().minVoltage();
            session.maxVoltage = saved.extrema().maxVoltage();
            session.maxSpread = saved.extrema().maxSpread();
        }
        // Original temperature/altitude baselines were not persisted; do not invent a full-trip delta.
        session.resumed = true;
        return session;
    }

    /**
     * Feed ordered measurements in milliseconds on the same monotonic clock.
     * Use a non-null local source label. Discharge is positive, recovery negative.
     * Returns false for ignored samples (pause, timing or source mismatch).
     */
    public boolean sample(String source, long elapsed, long watts, double amps, int soc) {
        if (paused() || elapsed < startedElapsed || elapsed <= previousElapsed) return false;
        if (device == null) device = source;
        if (!device.equals(source)) {
            changedDevice = true;
            markGap();
            return false;
        }
        if (startSoc == null) startSoc = soc;
        endSoc = soc;
        peakWatts = Math.max(peakWatts, watts);
        peakAmps = Math.max(peakAmps, amps);

        long interval = elapsed - previousElapsed;
        if (previousElapsed >= 0 && interval < GAP_MS) {
            wattMillisOut += areaAboveZero(previousWatts, watts, interval);
            wattMillisIn += areaAboveZero(-previousWatts, -watts, interval);
            ampMillisOut += areaAboveZero(previousAmps, amps, interval);
            ampMillisIn += areaAboveZero(-previousAmps, -amps, interval);
            coveredMillis += interval;
        }
        previousElapsed = elapsed;
        previousWatts = watts;
        previousAmps = amps;
        return true;
    }

    public String firstDevice() { return device; }
    public boolean changedDevice() { return changedDevice; }

    public void observeBattery(double voltage, Integer hottestProbe, Integer spread) {
        if (Double.isFinite(voltage) && voltage > 0) {
            minVoltage = minVoltage == null ? voltage : Math.min(minVoltage, voltage);
            maxVoltage = maxVoltage == null ? voltage : Math.max(maxVoltage, voltage);
        }
        if (hottestProbe != null && !resumed) {
            if (firstTemperature == null) firstTemperature = hottestProbe;
            else temperatureRise = Math.max(temperatureRise == null ? 0 : temperatureRise, hottestProbe - firstTemperature);
        }
        if (spread != null) maxSpread = maxSpread == null ? spread : Math.max(maxSpread, spread);
    }

    public void observeAltitude(double meters) {
        if (resumed || !Double.isFinite(meters)) return;
        if (firstAltitude == null) firstAltitude = meters;
        else altitudeChange = meters - firstAltitude;
    }

    public void markGap() {
        previousElapsed = -1;
    }

    public boolean paused() { return pauseStart >= 0; }

    public void togglePause(long now) {
        if (paused()) {
            pausedMillis += Math.max(0, now - pauseStart);
            pauseStart = -1;
        } else pauseStart = now;
        markGap();
    }

    public Long pausedWallEnd(long now) {
        return paused() || pausedMillis > 0 ? startedAt + Math.max(0, now - startedElapsed) : null;
    }

    public Summary snapshot(long now) {
        Current current = startSoc == null ? null : new Current(
                ampMillisOut / MILLIS_PER_HOUR, ampMillisIn / MILLIS_PER_HOUR, peakAmps);
        Extrema extrema = new Extrema(minVoltage, maxVoltage, temperatureRise, maxSpread, altitudeChange);
        long active = Math.max(0, (paused() ? pauseStart : now) - startedElapsed - pausedMillis);
        return new Summary(startedAt, active, coveredMillis,
                wattMillisOut / MILLIS_PER_HOUR, wattMillisIn / MILLIS_PER_HOUR, peakWatts, startSoc, endSoc, current, extrema);
    }

    private static double areaAboveZero(double from, double to, long millis) {
        double high = Math.max(from, to);
        if (high <= 0) return 0;
        double low = Math.min(from, to);
        if (low >= 0) return millis * (low + high) / 2.0;
        return millis * high / (high - low) * high / 2.0;
    }
}
