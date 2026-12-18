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
 * Use one Looper for construction, start, send, stop and close. Forward GATT events from any thread.
 * Keep GATT writes exclusive until the current operation finishes.
 */
public final class BleJpegWriter implements AutoCloseable {
    public enum Result {
        CONFIRMED, REJECTED, PERMISSION, WRITE_FAILED, WRITE_TIMEOUT, ACK_TIMEOUT, DISCONNECTED, CANCELLED,
        PROJECTION_READY, PROJECTION_STOPPED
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
    private volatile byte[] inFlight;
    private ProjectionStep step = ProjectionStep.EXTERNAL;
    private boolean withResponse;
    private int retries;

    private final Runnable writeTimeout = () -> finish(Result.WRITE_TIMEOUT);
    private final Runnable ackTimeout = () -> finish(Result.ACK_TIMEOUT);
    private final Runnable next = this::write;
    private final Runnable ready = this::readyToSend;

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

    private void checkOpen() {
        checkThread();
        if (step == ProjectionStep.CLOSED) throw new IllegalStateException("Writer closed");
    }

    /** Optional. Wait for PROJECTION_READY before sending. No display status is inferred. */
    public boolean startProjection() {
        checkOpen();
        ProjectionStep target = step.start();
        if (active != null || target == step) return false;
        step = target;
        retries = 0;
        handler.post(next);
        return true;
    }

    private void readyToSend() {
        if (step != ProjectionStep.SETTLING) return;
        step = ProjectionStep.READY;
        listener.accept(Result.PROJECTION_READY);
    }

    /** Stop only a session started here. Drain a pending ATT write before the two exit packets. */
    public boolean stopProjection() {
        checkOpen();
        ProjectionStep target = step.stop(inFlight != null);
        if (step == target) return false;
        handler.removeCallbacks(ready);
        handler.removeCallbacks(next);
        handler.removeCallbacks(ackTimeout);
        boolean cancelledImage = active != null;
        active = null;
        retries = 0;
        step = target;
        if (step == ProjectionStep.STOP) handler.post(next);
        if (step == ProjectionStep.STOPPED) listener.accept(Result.PROJECTION_STOPPED);
        if (cancelledImage) listener.accept(Result.CANCELLED);
        return true;
    }

    /** Send one bitmap. False means busy or outside an explicitly started sending window. */
    public boolean send(Bitmap bitmap) {
        checkOpen();
        if (active != null || !step.canSend()) return false;
        active = new BleJpegTransfer(InstrumentJpeg.encode(bitmap), mtu);
        retries = 0;
        handler.post(next);
        return true;
    }

    @SuppressLint("MissingPermission")
    @SuppressWarnings("deprecation")
    private void write() {
        if (inFlight != null || (active != null && active.awaitingAck())) return;
        byte[] packet = active == null ? step.packet() : active.packet();
        withResponse = active == null || active.needsWriteResponse();
        int type = withResponse ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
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
            finish(Result.PERMISSION);
            return;
        } catch (IllegalStateException | IllegalArgumentException unavailable) {
            finish(Result.WRITE_FAILED);
            return;
        }
        if (status != BluetoothStatusCodes.SUCCESS) {
            inFlight = null;
            if (status == BluetoothStatusCodes.ERROR_MISSING_BLUETOOTH_CONNECT_PERMISSION) finish(Result.PERMISSION);
            else if (status == BluetoothStatusCodes.ERROR_GATT_WRITE_REQUEST_BUSY && retries++ < 2) handler.postDelayed(next, 40);
            else finish(Result.WRITE_FAILED);
            return;
        }
        retries = 0;
        handler.postDelayed(writeTimeout, 3_500);
        if (active != null) {
            active.submitted();
            if (withResponse) handler.postDelayed(ackTimeout, 4_000);
        }
    }

    /** Forward BluetoothGattCallback.onCharacteristicWrite, including no-response writes. */
    public void onCharacteristicWrite(BluetoothGatt source, BluetoothGattCharacteristic channel, int status) {
        byte[] pending = inFlight;
        if (pending == null || source != gatt || channel != tx) return;
        handler.post(() -> {
            if (pending != inFlight) return;
            handler.removeCallbacks(writeTimeout);
            inFlight = null;
            if (status != BluetoothGatt.GATT_SUCCESS) finish(Result.WRITE_FAILED);
            else if (active != null) advance();
            else {
                step = step.afterWrite();
                switch (step) {
                    case SETTLING -> handler.postDelayed(ready, 320);
                    case STOP, RESET -> handler.post(next);
                    case STOPPED -> listener.accept(Result.PROJECTION_STOPPED);
                    default -> throw new IllegalStateException("Unexpected display transition");
                }
            }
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
        if (inFlight != null || active.awaitingAck()) return;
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
        handler.removeCallbacks(ready);
        handler.removeCallbacks(next);
        handler.removeCallbacks(writeTimeout);
        handler.removeCallbacks(ackTimeout);
        boolean notify = active != null || switch (step) {
            case START, SETTLING, DRAIN, STOP, RESET -> true;
            case READY, NEEDS_STOP -> result == Result.DISCONNECTED;
            default -> false;
        };
        if (result == Result.ACK_TIMEOUT && step == ProjectionStep.READY && inFlight == null) {
            // No ambiguous ATT write remains. Allow an explicit stop but no further images.
            step = ProjectionStep.NEEDS_STOP;
        } else if (result != Result.CONFIRMED && result != Result.REJECTED) {
            step = ProjectionStep.CLOSED;
        }
        active = null;
        inFlight = null;
        if (notify) listener.accept(result);
    }

    /** Local cancellation only. To exit display mode, first stopProjection and wait for PROJECTION_STOPPED. */
    @Override public void close() {
        checkThread();
        finish(Result.CANCELLED);
    }
}
