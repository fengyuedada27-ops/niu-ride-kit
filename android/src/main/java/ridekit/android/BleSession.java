// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothStatusCodes;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.security.GeneralSecurityException;
import java.security.ProviderException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * One authorized device, one GATT connection and one authentication attempt.
 * The host discovers services, subscribes to notifications and owns disconnection.
 * Use the constructing Looper for public operations. Forward GATT callbacks from any thread.
 */
public final class BleSession implements AutoCloseable {
    public enum Profile { EA52, EA51 }
    public enum Event {
        AUTHENTICATED, REJECTED, AUTH_TIMEOUT, CRYPTO_ERROR, PERMISSION,
        WRITE_FAILED, WRITE_TIMEOUT, DISCONNECTED, CANCELLED, READ_TIMEOUT, INVALID_READ
    }

    private final BluetoothGatt gatt;
    private final Profile profile;
    private final BluetoothGattCharacteristic rx, tx;
    private final Consumer<Event> listener;
    final Handler handler;
    private volatile BleHandshake handshake;
    private volatile BleJpegWriter images;
    private volatile TelemetryRead reading;
    private volatile byte[] inFlight;
    private byte[] outbound, earlyReply, earlyPing;
    private boolean closed, awaitingReply, imageQueued, writingImage, retryPending;
    private int retries;

    private final Runnable authTimeout = () -> end(Event.AUTH_TIMEOUT);
    private final Runnable writeTimeout = () -> end(Event.WRITE_TIMEOUT);
    private final Runnable retry = () -> { retryPending = false; drain(); };

    /** Select the exact profile whose notification characteristic the host subscribed to. */
    public BleSession(BluetoothGatt gatt, Profile profile, Consumer<Event> listener) {
        this.gatt = Objects.requireNonNull(gatt);
        this.profile = Objects.requireNonNull(profile);
        this.listener = Objects.requireNonNull(listener);
        handler = new Handler(Objects.requireNonNull(Looper.myLooper(), "Looper required"));
        String suffix = "-f315-4f60-9fb8-838830da" + (profile == Profile.EA52 ? "ea52" : "ea51");
        BluetoothGattService service = gatt.getService(UUID.fromString("8ec94e30" + suffix));
        rx = service == null ? null : service.getCharacteristic(UUID.fromString("8ec94e31" + suffix));
        tx = service == null ? null : service.getCharacteristic(UUID.fromString("8ec94e32" + suffix));
        int writes = BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE;
        if (rx == null || (rx.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                || tx == null || (tx.getProperties() & writes) != writes) {
            throw new IllegalArgumentException("Compatible instrument channel required");
        }
    }

    // The existing writer constructor is for a connection already authenticated by its host.
    static BleSession forImages(BluetoothGatt gatt, BleJpegWriter writer) {
        BleSession link = new BleSession(gatt, Profile.EA52, event -> {});
        link.images = writer;
        return link;
    }

    private void checkThread() {
        if (Looper.myLooper() != handler.getLooper()) throw new IllegalStateException("Use the session's Looper");
    }

    boolean isClosed() {
        checkThread();
        return closed;
    }

    boolean canAuthenticate() {
        return !isClosed() && handshake == null && images == null;
    }

    @SuppressLint("MissingPermission")
    boolean matches(String address) {
        checkThread();
        String peer = gatt.getDevice().getAddress();
        if (peer == null) return false;
        String compact = address.replace(":", "");
        return !compact.matches("0{12}|F{12}|020{10}") && compact.equalsIgnoreCase(peer.replace(":", ""));
    }

    /** Consumes the 16 raw key bytes synchronously. The caller owns and clears the input array. */
    public void authenticate(byte[] key) {
        if (!canAuthenticate()) throw new IllegalStateException("Session already used");
        if (key == null || key.length != 16) throw new IllegalArgumentException("Expected 16 key bytes");
        try {
            handshake = new BleHandshake(profile == Profile.EA51);
            outbound = handshake.begin(key);
        } catch (GeneralSecurityException | ProviderException failure) {
            end(Event.CRYPTO_ERROR);
            return;
        }
        handler.postDelayed(authTimeout, 8_000);
        handler.post(this::drain);
    }

    /**
     * Request one fixed snapshot after AUTHENTICATED. A busy session returns false.
     * On success the callback runs once. On failure or cancellation the session event
     * ends the read instead. No automatic polling or retry after a timeout.
     */
    public boolean readTelemetry(Consumer<BleTelemetry> received) {
        checkThread();
        Objects.requireNonNull(received);
        if (closed || handshake == null || !handshake.ready()) throw new IllegalStateException("Authentication required");
        if (reading != null || (images != null && !images.stopped())) return false;
        reading = new TelemetryRead(received);
        handler.post(reading::next);
        return true;
    }

    boolean readingTelemetry() { return reading != null; }

    private final class TelemetryRead {
        final BleTelemetry.Read plan = new BleTelemetry.Read();
        final Consumer<BleTelemetry> received;
        final Runnable timeout = () -> end(Event.READ_TIMEOUT);
        volatile byte[] packet;
        byte[] reply;
        boolean submitted;

        TelemetryRead(Consumer<BleTelemetry> received) { this.received = received; }

        void next() {
            if (closed || reading != this) return;
            try {
                packet = handshake.telemetryRequest(plan);
            } catch (GeneralSecurityException | ProviderException failure) {
                end(Event.CRYPTO_ERROR);
                return;
            }
            drain();
        }

        void submitted() {
            submitted = true;
            handler.postDelayed(timeout, 4_000);
        }

        void receive(byte[] expected, byte[] frame) {
            if (closed) return;
            if (reading != this || !submitted || packet != expected || reply != null) {
                end(Event.INVALID_READ);
                return;
            }
            reply = frame;
            advance();
        }

        // Notification and local write completion can arrive in either order.
        void advance() {
            if (reply == null || inFlight == packet) return;
            handler.removeCallbacks(timeout);
            try {
                handshake.telemetryReply(plan, reply);
            } catch (IllegalArgumentException malformed) {
                end(Event.INVALID_READ);
                return;
            } catch (GeneralSecurityException | ProviderException failure) {
                end(Event.CRYPTO_ERROR);
                return;
            }
            clear();
            if (plan.done()) {
                reading = null;
                received.accept(plan.result());
            } else {
                handler.postDelayed(this::next, 100);
            }
        }

        void clear() {
            BleHandshake.wipe(packet);
            BleHandshake.wipe(reply);
            packet = reply = null;
            submitted = false;
        }
    }

    private boolean readResponse(byte[] value) {
        if (profile == Profile.EA51) {
            if (value.length < 2 || value[0] != 1) return false;
            int op = value[1] & 255;
            return op == 0xa1 || op == 0x81 || op == 0xe1 || op == 0xc1;
        }
        return value.length >= 5 && value[0] == 0x5a && (value[1] & 255) == 0xa5
                && ((value[4] & 255) == 0x81 || (value[4] & 255) == 0xc1);
    }

    /** Create once after AUTHENTICATED. Keep forwarding callbacks to this session only. */
    public BleJpegWriter projection(int negotiatedMtu, Consumer<BleJpegWriter.Result> results) {
        checkThread();
        if (closed || handshake == null || !handshake.ready()) throw new IllegalStateException("Authentication required");
        if (profile != Profile.EA52) throw new IllegalStateException("Projection requires EA52");
        if (reading != null) throw new IllegalStateException("Telemetry read in progress");
        if (images != null) throw new IllegalStateException("Projection writer already created");
        images = new BleJpegWriter(this, negotiatedMtu, results);
        return images;
    }

    void queueImage() {
        imageQueued = true;
        drain();
    }

    boolean imageInFlight() { return writingImage && inFlight != null; }

    void cancelQueuedImage() {
        imageQueued = false;
        if (writingImage && retryPending) {
            handler.removeCallbacks(retry);
            retryPending = false;
            retries = 0;
            if (outbound != null) handler.post(this::drain);
        }
    }

    // Handshake and keepalive have priority. Reads and projection cannot overlap.
    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private void drain() {
        if (closed || retryPending || inFlight != null) return;
        boolean query = outbound == null && reading != null && reading.packet != null && !reading.submitted;
        boolean image = outbound == null && !query;
        if (image && !imageQueued) return;
        if (image != writingImage) retries = 0;
        writingImage = image;
        byte[] packet = image ? images.packet() : query ? reading.packet : outbound;
        boolean response = image ? images.needsResponse() : query || !handshake.ready();
        int type = response ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        int status;
        inFlight = packet;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                status = gatt.writeCharacteristic(tx, packet, type);
            } else {
                tx.setWriteType(type);
                status = tx.setValue(packet) && gatt.writeCharacteristic(tx)
                        ? BluetoothStatusCodes.SUCCESS : BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY;
            }
        } catch (SecurityException denied) {
            end(Event.PERMISSION);
            return;
        } catch (IllegalArgumentException | IllegalStateException unavailable) {
            end(Event.WRITE_FAILED);
            return;
        }
        if (status != BluetoothStatusCodes.SUCCESS) {
            inFlight = null;
            if (status == BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION) end(Event.PERMISSION);
            else if (status == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY && retries++ < 2) {
                retryPending = true;
                handler.postDelayed(retry, 40);
            } else end(Event.WRITE_FAILED);
            return;
        }
        retries = 0;
        handler.postDelayed(writeTimeout, 3_500);
        if (image) {
            imageQueued = false;
            images.submitted(response);
        } else if (query) {
            reading.submitted();
        } else {
            outbound = null;
            awaitingReply = response;
        }
    }

    /** Include local completions for no-response writes. */
    public void onCharacteristicWrite(BluetoothGatt source, BluetoothGattCharacteristic channel, int status) {
        byte[] pending = inFlight;
        if (pending == null || source != gatt || channel != tx) return;
        handler.post(() -> {
            if (pending != inFlight || closed) return;
            handler.removeCallbacks(writeTimeout);
            if (status != BluetoothGatt.GATT_SUCCESS) {
                end(Event.WRITE_FAILED);
                return;
            }
            inFlight = null;
            if (writingImage) images.written();
            else if (reading != null && reading.packet == pending) reading.advance();
            else {
                BleHandshake.wipe(pending);
                if (earlyReply != null) {
                    byte[] reply = earlyReply;
                    earlyReply = null;
                    accept(reply);
                }
            }
            drain();
        });
    }

    /** Only the selected connection and notification characteristic can advance this session. */
    public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic channel, byte[] value) {
        if (source != gatt || channel != rx || value == null || value.length == 0 || value.length > 512) return;
        TelemetryRead current = reading;
        if (current != null && readResponse(value)) {
            byte[] expected = current.packet;
            byte[] copy = value.clone();
            handler.post(() -> current.receive(expected, copy));
        } else if (handshake != null && value[0] == 1 && value.length == 20) {
            byte[] copy = value.clone();
            handler.post(() -> accept(copy));
        } else {
            BleJpegWriter writer = images;
            if (writer != null) writer.notification(value);
        }
    }

    private void accept(byte[] frame) {
        boolean completed = false;
        try {
            if (closed) return;
            if (handshake.ready()) {
                if (frame[1] != 0x25) return;
                if (outbound != null) {
                    end(Event.REJECTED);
                    return;
                }
                outbound = handshake.keepAlive(frame);
            } else {
                // The instrument can finish and request a keepalive before Android
                // confirms the last write. Buffer one ping, but never answer it early.
                if (earlyReply != null && earlyReply[1] == (byte) 0x85 && frame[1] == 0x25 && earlyPing == null) {
                    earlyPing = frame.clone();
                    return;
                }
                if (!awaitingReply || earlyReply != null) {
                    end(Event.REJECTED);
                    return;
                }
                if (inFlight != null) {
                    earlyReply = frame.clone();
                    return;
                }
                awaitingReply = false;
                outbound = handshake.receive(frame);
                completed = handshake.ready();
                if (completed && earlyPing != null) {
                    outbound = handshake.keepAlive(earlyPing);
                    BleHandshake.wipe(earlyPing);
                    earlyPing = null;
                }
            }
        } catch (IllegalArgumentException invalid) {
            end(Event.REJECTED);
            return;
        } catch (GeneralSecurityException | ProviderException unavailable) {
            end(Event.CRYPTO_ERROR);
            return;
        } finally {
            BleHandshake.wipe(frame);
        }
        if (completed) {
            handler.removeCallbacks(authTimeout);
            listener.accept(Event.AUTHENTICATED);
        }
        drain();
    }

    /** Forward disconnection or service invalidation. A reconnect needs a new session. */
    public void onDisconnected(BluetoothGatt source) {
        if (source == gatt) handler.post(() -> end(Event.DISCONNECTED));
    }

    private void end(Event event) {
        if (closed) return;
        closed = true;
        handler.removeCallbacksAndMessages(null);
        boolean notify = reading != null || event == Event.CRYPTO_ERROR
                || (handshake != null && (event != Event.CANCELLED || !handshake.ready()));
        if (reading != null) reading.clear();
        reading = null;
        if (handshake != null) handshake.close();
        BleHandshake.wipe(outbound);
        BleHandshake.wipe(earlyReply);
        BleHandshake.wipe(earlyPing);
        if (!writingImage) BleHandshake.wipe(inFlight);
        outbound = earlyReply = earlyPing = inFlight = null;
        try {
            if (images != null) images.sessionEnded(event);
        } finally {
            if (notify) listener.accept(event);
        }
    }

    /** Drop local session state and cancel future writes. The host still owns the GATT connection. */
    @Override public void close() {
        checkThread();
        end(Event.CANCELLED);
    }
}
