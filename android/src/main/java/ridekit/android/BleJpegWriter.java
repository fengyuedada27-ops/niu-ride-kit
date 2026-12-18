// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothStatusCodes;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import ridekit.BleJpegTransfer;

/**
 * Sends one rendered image at a time on an existing, authorized EA52 connection.
 * The host owns service discovery, notifications, MTU negotiation and disconnection.
 * Use a single Looper for construction, send and close. Forward GATT events from any thread.
 * Do not issue other GATT operations while a frame is outstanding.
 */
public final class BleJpegWriter implements AutoCloseable {
    public enum Result {
        CONFIRMED, REJECTED, PERMISSION, WRITE_FAILED, WRITE_TIMEOUT, ACK_TIMEOUT, DISCONNECTED, CANCELLED
    }

    private static final UUID SERVICE = UUID.fromString("8ec94e30-f315-4f60-9fb8-838830daea52");
    private static final UUID NOTIFY = UUID.fromString("8ec94e31-f315-4f60-9fb8-838830daea52");
    private static final UUID WRITE = UUID.fromString("8ec94e32-f315-4f60-9fb8-838830daea52");

    private final BluetoothGatt gatt;
    private final BluetoothGattCharacteristic rx, tx;
    private final int mtu;
    private final Handler handler;
    private final Consumer<Result> listener;
    private volatile BleJpegTransfer active;
    private boolean closed, inFlight, withResponse;
    private int retries;

    private final Runnable writeTimeout = () -> finish(Result.WRITE_TIMEOUT);
    private final Runnable ackTimeout = () -> finish(Result.ACK_TIMEOUT);
    private final Runnable next = this::write;

    /** Use the MTU reported for this connection and subscribe to notifications before sending. */
    public BleJpegWriter(BluetoothGatt gatt, int negotiatedMtu, Consumer<Result> listener) {
        if (negotiatedMtu < 26 || negotiatedMtu > 517) throw new IllegalArgumentException("Expected ATT MTU 26..517");
        this.gatt = Objects.requireNonNull(gatt);
        this.mtu = negotiatedMtu;
        this.listener = Objects.requireNonNull(listener);
        handler = new Handler(Objects.requireNonNull(Looper.myLooper(), "Looper required"));
        BluetoothGattService service = gatt.getService(SERVICE);
        rx = service == null ? null : service.getCharacteristic(NOTIFY);
        tx = service == null ? null : service.getCharacteristic(WRITE);
        int writes = BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE;
        if (rx == null || (rx.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0
                || tx == null || (tx.getProperties() & writes) != writes) {
            throw new IllegalArgumentException("Compatible image channel required");
        }
    }

    private void checkThread() {
        if (Looper.myLooper() != handler.getLooper()) throw new IllegalStateException("Use the writer's Looper");
    }

    /** Compresses the bitmap now. False means busy. Only CONFIRMED indicates a positive display reply. */
    public boolean send(Bitmap bitmap) {
        checkThread();
        if (closed) throw new IllegalStateException("Writer closed");
        if (active != null) return false;
        active = new BleJpegTransfer(InstrumentJpeg.encode(bitmap), mtu);
        retries = 0;
        handler.post(next);
        return true;
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private void write() {
        if (active == null || inFlight || active.awaitingAck()) return;
        byte[] packet = active.packet();
        withResponse = active.needsWriteResponse();
        int type = withResponse ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        boolean accepted;
        boolean busy;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                int status = gatt.writeCharacteristic(tx, packet, type);
                if (status == BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION) {
                    finish(Result.PERMISSION);
                    return;
                }
                accepted = status == BluetoothStatusCodes.SUCCESS;
                busy = status == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY;
            } else {
                tx.setWriteType(type);
                accepted = tx.setValue(packet) && gatt.writeCharacteristic(tx);
                busy = !accepted;
            }
        } catch (SecurityException denied) {
            finish(Result.PERMISSION);
            return;
        } catch (IllegalStateException | IllegalArgumentException unavailable) {
            finish(Result.WRITE_FAILED);
            return;
        }
        if (!accepted) {
            if (busy && retries++ < 2) handler.postDelayed(next, 40);
            else finish(Result.WRITE_FAILED);
            return;
        }
        retries = 0;
        inFlight = true;
        active.submitted();
        handler.postDelayed(writeTimeout, 3_500);
        if (withResponse) handler.postDelayed(ackTimeout, 4_000);
    }

    /** Forward BluetoothGattCallback.onCharacteristicWrite, including no-response writes. */
    public void onCharacteristicWrite(BluetoothGatt source, BluetoothGattCharacteristic channel, int status) {
        BleJpegTransfer frame = active;
        if (frame == null || source != gatt || channel != tx) return;
        handler.post(() -> {
            if (frame != active || !inFlight) return;
            handler.removeCallbacks(writeTimeout);
            inFlight = false;
            if (status != BluetoothGatt.GATT_SUCCESS) finish(Result.WRITE_FAILED);
            else advance();
        });
    }

    /** Forward the notification bytes. They are used only to verify image acknowledgements. */
    public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic channel, byte[] value) {
        BleJpegTransfer frame = active;
        if (frame == null || source != gatt || channel != rx || value == null || value.length > 512) return;
        byte[] copy = value.clone();
        handler.post(() -> {
            if (frame != active || frame.appendAck(copy) == BleJpegTransfer.Ack.IGNORED) return;
            handler.removeCallbacks(ackTimeout);
            advance();
        });
    }

    // A notification may arrive before Android reports the corresponding local write.
    private void advance() {
        if (inFlight || active.awaitingAck()) return;
        switch (active.stage()) {
            case COMPLETE -> finish(Result.CONFIRMED);
            case REJECTED -> finish(Result.REJECTED);
            default -> handler.postDelayed(next, withResponse ? 0 : 20);
        }
    }

    /** Forward a disconnect or invalidated services. A new connection needs a new writer. */
    public void onDisconnected(BluetoothGatt source) {
        if (source == gatt) handler.post(() -> finish(Result.DISCONNECTED));
    }

    private void finish(Result result) {
        handler.removeCallbacks(next);
        handler.removeCallbacks(writeTimeout);
        handler.removeCallbacks(ackTimeout);
        if (result != Result.CONFIRMED && result != Result.REJECTED) closed = true;
        boolean notify = active != null;
        active = null;
        inFlight = false;
        if (notify) listener.accept(result);
    }

    /** Cancel further packets without closing or writing to the host's connection. */
    @Override public void close() {
        checkThread();
        finish(Result.CANCELLED);
    }
}
