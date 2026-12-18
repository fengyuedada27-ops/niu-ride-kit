// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import android.os.Handler;
import android.os.Looper;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;

/**
 * Optional owner sign-in for the mainland service. One account per instance.
 * Call on the constructing Looper. Network operations run on a single worker.
 * Close on sign-out or cancellation. The caller owns the GATT connection.
 */
public final class NiuAccount implements AutoCloseable {
    public enum Result {
        SIGNED_IN, AUTH_STARTED, LOGIN_REJECTED, VERIFICATION_REQUIRED, RATE_LIMITED,
        EXPIRED, NOT_OWNER, DEVICE_MISMATCH, BLE_UNAVAILABLE, INVALID_RESPONSE, UNAVAILABLE, NO_DATA
    }

    /** Opaque selection from this sign-in. No public constructor, serial number or credentials. */
    public static final class Vehicle {
        private final String id, label;

        private Vehicle(String id, String label) {
            this.id = id;
            this.label = label;
        }

        public String label() { return label; }
        @Override public String toString() { return "Vehicle[redacted]"; }
    }

    // An ambiguous entry is ineligible even if one occurrence claims ownership.
    static final class Owners {
        // A null value disqualifies the ID, including a shared entry seen before an owner entry.
        private final Map<String, Vehicle> entries = new LinkedHashMap<>();

        void add(Object serial, Object owner, String label) {
            if (!(serial instanceof String id) || id.length() > 128 || id.equalsIgnoreCase("null")
                    || !id.matches("[A-Za-z0-9._-]+")) return;
            String canonical = id.toUpperCase(Locale.ROOT);
            boolean eligible = Boolean.TRUE.equals(owner) && !entries.containsKey(canonical);
            entries.put(canonical, eligible ? new Vehicle(id, label) : null);
        }

        List<Vehicle> list() {
            List<Vehicle> result = new ArrayList<>();
            for (Vehicle entry : entries.values()) if (entry != null) result.add(entry);
            return Collections.unmodifiableList(result);
        }

        boolean stillOwns(Vehicle selected) {
            Vehicle current = entries.get(selected.id.toUpperCase(Locale.ROOT));
            return current != null && current.id.equals(selected.id);
        }
    }

    private static final String LOGIN = "https://account.niu.com/v3/api/oauth2/token";
    private static final String VEHICLES = "https://app-api.niu.com/v5/scooter/list";
    private static final String BOUND_BLE = "https://app-api.niu.com/v5/ble/bleinfo";
    private static final String VEHICLE_REPORT = "https://app-api.niu.com/v5/scooter/motor_data/index_info";
    private static final String BATTERY_REPORT = "https://app-api.niu.com/v3/motor_data/battery_info";
    private static final String TIRE_REPORT = "https://app-api.niu.com/v5/tire_gauge/realtime";
    private final Handler owner = new Handler(Objects.requireNonNull(Looper.myLooper(), "Looper required"));
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean closed;
    private boolean busy;
    private String token;
    private List<Vehicle> vehicles = Collections.emptyList();
    private BleSession linked;

    private void checkThread() {
        if (Looper.myLooper() != owner.getLooper()) throw new IllegalStateException("Use the account's Looper");
    }

    private void requireIdle() {
        checkThread();
        if (closed || busy) throw new IllegalStateException("Account closed or busy");
    }

    /** Clears the temporary password array before returning. Does not fetch any BLE key. */
    public void login(String account, char[] temporaryPassword, Consumer<Result> result) {
        Objects.requireNonNull(temporaryPassword);
        try {
            requireIdle();
            Objects.requireNonNull(result);
            if (token != null) throw new IllegalStateException("Already signed in");
            if (account == null || account.trim().isEmpty() || temporaryPassword.length == 0)
                throw new IllegalArgumentException("Missing sign-in input");
            byte[] form = form(account.trim(), temporaryPassword);
            execute(result, () -> {
                JSONObject data;
                try {
                    data = request(LOGIN, null, form, null);
                } finally {
                    Arrays.fill(form, (byte) 0);
                }
                JSONObject tokens = data.optJSONObject("token");
                Object value = tokens == null ? null : tokens.opt("access_token");
                if (!(value instanceof String signed) || !validToken(signed)) throw new Failure(Result.LOGIN_REJECTED);
                List<Vehicle> current = owners(signed).list();
                owner.post(() -> {
                    if (closed) return;
                    token = signed;
                    vehicles = current;
                    finish(result, Result.SIGNED_IN);
                });
            });
        } finally {
            Arrays.fill(temporaryPassword, '\0');
        }
    }

    /** A read-only snapshot. Only these exact objects may be selected. */
    public List<Vehicle> vehicles() {
        checkThread();
        return vehicles;
    }

    private boolean selectedHere(Vehicle selected, Consumer<Result> failure) {
        requireIdle();
        Objects.requireNonNull(failure);
        if (token != null && selected != null && vehicles.contains(selected)) return true;
        failure.accept(Result.NOT_OWNER);
        return false;
    }

    private void checkOwnership(Vehicle selected, String signed) throws IOException {
        if (!owners(signed).stillOwns(selected)) throw new Failure(Result.NOT_OWNER);
    }

    /**
     * Read one cloud snapshot without Bluetooth. Only the selected owner vehicle is queried.
     * One callback on this Looper unless closed. Inspect unavailable for partial results.
     */
    public void readCloudTelemetry(Vehicle selected, Consumer<CloudTelemetry> received, Consumer<Result> failure) {
        Objects.requireNonNull(received);
        if (!selectedHere(selected, failure)) return;
        String signed = token;
        execute(failure, () -> {
            checkOwnership(selected, signed);
            JSONObject vehicle = section(VEHICLE_REPORT, signed, selected);
            JSONObject battery = section(BATTERY_REPORT, signed, selected);
            JSONObject tires = section(TIRE_REPORT, signed, selected);
            CloudTelemetry data = new CloudTelemetry(vehicle, battery, tires, System.currentTimeMillis());
            if (data.empty()) throw new Failure(data.unavailable.isEmpty() ? Result.NO_DATA : Result.UNAVAILABLE);
            // The three requests may span a change in ownership. Discard the entire result if so.
            checkOwnership(selected, signed);
            owner.post(() -> {
                if (closed) return;
                busy = false;
                received.accept(data);
            });
        });
    }

    private JSONObject section(String endpoint, String signed, Vehicle selected) throws IOException {
        try {
            return request(endpoint, signed, null, selected);
        } catch (SocketTimeoutException timeout) {
            return null;
        }
    }

    /** Recheck ownership and hand the matching key directly to the selected GATT session. */
    public void authenticate(Vehicle selected, BleSession session, Consumer<Result> result) {
        if (!selectedHere(selected, result)) return;
        if ((linked != null && !linked.isClosed()) || !session.canAuthenticate()) {
            result.accept(Result.BLE_UNAVAILABLE);
            return;
        }
        String signed = token;
        execute(result, () -> {
            checkOwnership(selected, signed);
            JSONObject data = request(BOUND_BLE, signed, null, selected);
            if (!(data.opt("bleMac") instanceof String address)
                    || !(data.opt("blePassword") instanceof String password)
                    || !password.matches("[ -~]{16}") || password.trim().isEmpty()) throw new Failure(Result.INVALID_RESPONSE);
            String mac = address.trim().toUpperCase(Locale.ROOT);
            if (!mac.matches("(?:[A-F0-9]{2}:){5}[A-F0-9]{2}|[A-F0-9]{12}"))
                throw new Failure(Result.INVALID_RESPONSE);
            byte[] temporary = password.getBytes(StandardCharsets.US_ASCII);
            if (closed || !owner.post(() -> deliver(session, mac, temporary, result))) BleHandshake.wipe(temporary);
        });
    }

    private void deliver(BleSession session, String address, byte[] temporary, Consumer<Result> result) {
        Result outcome;
        try {
            if (closed) return;
            if (!session.canAuthenticate()) outcome = Result.BLE_UNAVAILABLE;
            else if (!session.matches(address)) outcome = Result.DEVICE_MISMATCH;
            else {
                linked = session;
                session.authenticate(temporary);
                outcome = session.isClosed() ? Result.BLE_UNAVAILABLE : Result.AUTH_STARTED;
            }
        } catch (SecurityException unavailable) {
            outcome = Result.BLE_UNAVAILABLE;
        } finally {
            BleHandshake.wipe(temporary);
        }
        if (!closed) finish(result, outcome);
    }

    private Owners owners(String signed) throws IOException {
        JSONObject data = request(VEHICLES, signed, null, null);
        JSONArray items = data.optJSONArray("items");
        if (items == null) throw new Failure(Result.INVALID_RESPONSE);
        Owners owners = new Owners();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String label = "Vehicle " + (i + 1);
            for (String field : new String[]{"scooter_name", "scooterName", "sku_name", "skuName", "model_name"}) {
                if (!(item.opt(field) instanceof String raw)) continue;
                String clean = raw.replaceAll("[\\p{Cntrl}\\p{Cf}]+", " ").trim();
                if (clean.isEmpty() || clean.equalsIgnoreCase("null")
                        || clean.toUpperCase(Locale.ROOT).contains(item.optString("sn_id").toUpperCase(Locale.ROOT))) continue;
                label = clean.substring(0, clean.offsetByCodePoints(0, Math.min(72, clean.codePointCount(0, clean.length()))));
                break;
            }
            owners.add(item.opt("sn_id"), item.opt("isMaster"), label);
        }
        return owners;
    }


    private interface Operation { void run() throws IOException; }

    private static final class Failure extends IOException {
        private static final long serialVersionUID = 1L;
        final Result result;
        Failure(Result result) { this.result = result; }
    }

    private void execute(Consumer<Result> result, Operation operation) {
        busy = true;
        worker.execute(() -> {
            try {
                operation.run();
            } catch (Failure denied) {
                owner.post(() -> finish(result, denied.result));
            } catch (IOException | SecurityException unavailable) {
                owner.post(() -> finish(result, Result.UNAVAILABLE));
            }
        });
    }

    private void finish(Consumer<Result> result, Result event) {
        if (closed) return;
        busy = false;
        if (event == Result.EXPIRED || event == Result.NOT_OWNER) close();
        result.accept(event);
    }

    /** Invalidate local selections and any session started here. Discard late responses. */
    @Override public void close() {
        checkThread();
        if (closed) return;
        closed = true;
        token = null;
        vehicles = Collections.emptyList();
        worker.shutdown();
        if (linked != null) linked.close();
        linked = null;
    }

    private static boolean validToken(String value) {
        if (value.isEmpty() || value.length() > 8192 || value.equalsIgnoreCase("null")) return false;
        for (int i = 0; i < value.length(); i++)
            if (value.charAt(i) < 33 || value.charAt(i) > 126) return false;
        return true;
    }

    private static String escape(String value) throws IOException {
        return URLEncoder.encode(value, "UTF-8");
    }

    // The service requires a legacy digest in the HTTPS form. Treat it like the password.
    private static byte[] form(String account, char[] password) {
        ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(password));
        byte[] digest = null;
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            md.update(encoded);
            digest = md.digest();
            byte[] start = ("account=" + escape(account) + "&password=").getBytes(StandardCharsets.US_ASCII);
            byte[] end = "&grant_type=password&scope=base&app_id=niu_ktdrr960".getBytes(StandardCharsets.US_ASCII);
            ByteBuffer form = ByteBuffer.allocate(start.length + digest.length * 2 + end.length);
            form.put(start);
            for (byte b : digest) {
                form.put((byte) Character.forDigit((b >>> 4) & 15, 16));
                form.put((byte) Character.forDigit(b & 15, 16));
            }
            return form.put(end).array();
        } catch (NoSuchAlgorithmException | IOException unavailable) {
            throw new IllegalStateException("Sign-in encoding unavailable");
        } finally {
            encoded.rewind();
            while (encoded.hasRemaining()) encoded.put((byte) 0);
            if (digest != null) Arrays.fill(digest, (byte) 0);
        }
    }

    private JSONObject request(String endpoint, String signed, byte[] form, Vehicle selected) throws IOException {
        if (closed) throw new Failure(Result.UNAVAILABLE);
        boolean login = LOGIN.equals(endpoint);
        boolean key = BOUND_BLE.equals(endpoint);
        boolean dashboard = VEHICLE_REPORT.equals(endpoint) || TIRE_REPORT.equals(endpoint);
        boolean cloud = dashboard || BATTERY_REPORT.equals(endpoint);
        if (login) {
            if (form == null || signed != null) throw new Failure(Result.INVALID_RESPONSE);
        } else if (signed == null || form != null || !(key || cloud || VEHICLES.equals(endpoint))) {
            throw new Failure(Result.INVALID_RESPONSE);
        }
        if ((selected != null) != (key || cloud)) throw new Failure(Result.INVALID_RESPONSE);
        String url = selected == null ? endpoint : endpoint + "?sn=" + escape(selected.id);
        HttpsURLConnection connection = (HttpsURLConnection) new URL(url).openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(7000);
            connection.setReadTimeout(9000);
            connection.setRequestProperty("Cache-Control", "no-store, no-cache");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Accept-Language", "zh-CN");
            connection.setRequestProperty("User-Agent", "NIURideKit/1 (Android)");
            if (signed != null) connection.setRequestProperty("token", signed);
            if (key || dashboard) {
                // Versioned response format used by the mainland Android service over HTTPS.
                connection.setRequestProperty("User-Agent", "manager/5.20.0 (android; Android "
                        + android.os.Build.VERSION.RELEASE + ");lang=zh-CN;clientIdentifier=Domestic;"
                        + "timezone=Asia/Shanghai;model=Android;deviceName=Android;ostype=android;integration=NIURideKit");
                if (key) connection.setRequestProperty("X-No-Encrypt", "1");
            }
            if (login) {
                connection.setRequestMethod("POST");
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
                connection.setFixedLengthStreamingMode(form.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(form); }
            }
            int http = connection.getResponseCode();
            if (http == 401) throw new Failure(login ? Result.LOGIN_REJECTED : Result.EXPIRED);
            if (http == 403) throw new Failure(Result.VERIFICATION_REQUIRED);
            if (http == 429) throw new Failure(Result.RATE_LIMITED);
            if (cloud && (http == 404 || (http >= 500 && http <= 599))) return null;
            if (http != 200) throw new Failure(Result.UNAVAILABLE);
            if (closed) throw new Failure(Result.UNAVAILABLE);
            JSONObject response;
            try (InputStream in = connection.getInputStream()) {
                response = read(in);
            }
            Object status = response.opt("status");
            if (!Integer.valueOf(0).equals(status) && (!login || status != null)) {
                String reason = (response.optString("desc") + " " + response.optString("message")).toLowerCase(Locale.ROOT);
                if (reason.contains("captcha") || reason.contains("验证码")) throw new Failure(Result.VERIFICATION_REQUIRED);
                if (Integer.valueOf(429).equals(status)) throw new Failure(Result.RATE_LIMITED);
                if (!login && (Integer.valueOf(1131).equals(status) || Integer.valueOf(401).equals(status)))
                    throw new Failure(Result.EXPIRED);
                throw new Failure(login ? Result.LOGIN_REJECTED : Result.INVALID_RESPONSE);
            }
            JSONObject data = response.optJSONObject("data");
            if (cloud && response.has("data") && response.isNull("data")) return null;
            if (data == null) throw new Failure(Result.INVALID_RESPONSE);
            if (selected != null && ((data.has("sn") && !selected.id.equals(data.opt("sn")))
                    || (data.has("sn_id") && !selected.id.equals(data.opt("sn_id")))))
                throw new Failure(Result.DEVICE_MISMATCH);
            if (cloud && data.has("isMaster") && !Boolean.TRUE.equals(data.opt("isMaster")))
                throw new Failure(Result.NOT_OWNER);
            return data;
        } finally {
            connection.disconnect();
        }
    }

    private JSONObject read(InputStream in) throws IOException {
        // One bounded, erasable byte buffer. Android's JSON parser also creates immutable strings.
        byte[] buffer = new byte[512 * 1024 + 1];
        try {
            int size = 0;
            while (!closed) {
                int count = in.read(buffer, size, buffer.length - size);
                if (count < 0) return new JSONObject(new String(buffer, 0, size, StandardCharsets.UTF_8));
                size += count;
                if (size == buffer.length) throw new Failure(Result.INVALID_RESPONSE);
            }
            throw new Failure(Result.UNAVAILABLE);
        } catch (JSONException malformed) {
            throw new Failure(Result.INVALID_RESPONSE);
        } finally {
            Arrays.fill(buffer, (byte) 0);
        }
    }
}
