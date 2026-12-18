// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;

import java.util.Objects;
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

    private final BleSession session;
    private final int mtu;
    private final Handler handler;
    private final Consumer<Result> listener;
    private volatile BleJpegTransfer active;
    private ProjectionStep step = ProjectionStep.EXTERNAL;
    private boolean withResponse;

    private final Runnable ackTimeout = () -> finish(Result.ACK_TIMEOUT);
    private final Runnable next = this::queuePacket;
    private final Runnable ready = this::readyToSend;

    /** Use the MTU reported for this connection and subscribe to notifications before sending. */
    public BleJpegWriter(BluetoothGatt gatt, int negotiatedMtu, Consumer<Result> listener) {
        if (negotiatedMtu < 26 || negotiatedMtu > 517) throw new IllegalArgumentException("Expected ATT MTU 26..517");
        this.mtu = negotiatedMtu;
        this.listener = Objects.requireNonNull(listener);
        session = BleSession.forImages(gatt, this);
        handler = session.handler;
    }

    BleJpegWriter(BleSession owner, int negotiatedMtu, Consumer<Result> listener) {
        if (negotiatedMtu < 26 || negotiatedMtu > 517) throw new IllegalArgumentException("Expected ATT MTU 26..517");
        session = owner;
        handler = session.handler;
        this.mtu = negotiatedMtu;
        this.listener = Objects.requireNonNull(listener);
    }

    private void checkThread() {
        if (Looper.myLooper() != handler.getLooper()) throw new IllegalStateException("Use the writer's Looper");
    }

    private void checkOpen() {
        checkThread();
        if (step == ProjectionStep.CLOSED) throw new IllegalStateException("Writer closed");
    }

    boolean stopped() { return step == ProjectionStep.STOPPED; }

    /** Optional. Wait for PROJECTION_READY before sending. No display status is inferred. */
    public boolean startProjection() {
        checkOpen();
        ProjectionStep target = step.start();
        if (session.readingTelemetry() || active != null || target == step) return false;
        step = target;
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
        ProjectionStep target = step.stop(session.imageInFlight());
        if (step == target) return false;
        handler.removeCallbacks(ready);
        handler.removeCallbacks(next);
        handler.removeCallbacks(ackTimeout);
        session.cancelQueuedImage();
        boolean cancelledImage = active != null;
        active = null;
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
        handler.post(next);
        return true;
    }

    private void queuePacket() {
        if (active == null || !active.awaitingAck()) session.queueImage();
    }

    byte[] packet() { return active == null ? step.packet() : active.packet(); }

    boolean needsResponse() { return active == null || active.needsWriteResponse(); }

    void submitted(boolean response) {
        withResponse = response;
        if (active != null) {
            active.submitted();
            if (withResponse) handler.postDelayed(ackTimeout, 4_000);
        }
    }

    void written() {
        if (active != null) {
            advance();
            return;
        }
        step = step.afterWrite();
        switch (step) {
            case SETTLING -> handler.postDelayed(ready, 320);
            case STOP, RESET -> handler.post(next);
            case STOPPED -> listener.accept(Result.PROJECTION_STOPPED);
            default -> throw new IllegalStateException("Unexpected display transition");
        }
    }

    /** For a host-authenticated connection, forward write completions to the writer. */
    public void onCharacteristicWrite(BluetoothGatt source, BluetoothGattCharacteristic channel, int status) {
        session.onCharacteristicWrite(source, channel, status);
    }

    /** With BleSession, forward callbacks to the session only. */
    public void onCharacteristicChanged(BluetoothGatt source, BluetoothGattCharacteristic channel, byte[] value) {
        session.onCharacteristicChanged(source, channel, value);
    }

    void notification(byte[] value) {
        BleJpegTransfer frame = active;
        if (frame == null) return;
        byte[] copy = value.clone();
        handler.post(() -> {
            if (frame != active || frame.appendAck(copy) == BleJpegTransfer.Ack.IGNORED) return;
            handler.removeCallbacks(ackTimeout);
            advance();
        });
    }

    // A notification may arrive before Android reports the corresponding local write.
    private void advance() {
        if (session.imageInFlight() || active.awaitingAck()) return;
        switch (active.stage()) {
            case COMPLETE -> finish(Result.CONFIRMED);
            case REJECTED -> finish(Result.REJECTED);
            default -> handler.postDelayed(next, withResponse ? 0 : 20);
        }
    }

    /** Forward a disconnect or invalidated services. A new connection needs a new writer. */
    public void onDisconnected(BluetoothGatt source) {
        session.onDisconnected(source);
    }

    void sessionEnded(BleSession.Event reason) {
        finish(switch (reason) {
            case DISCONNECTED -> Result.DISCONNECTED;
            case CANCELLED -> Result.CANCELLED;
            case PERMISSION -> Result.PERMISSION;
            case WRITE_TIMEOUT -> Result.WRITE_TIMEOUT;
            default -> Result.WRITE_FAILED;
        });
    }

    private void finish(Result result) {
        handler.removeCallbacks(ready);
        handler.removeCallbacks(next);
        handler.removeCallbacks(ackTimeout);
        boolean notify = active != null || switch (step) {
            case START, SETTLING, DRAIN, STOP, RESET -> true;
            case READY, NEEDS_STOP -> result == Result.DISCONNECTED;
            default -> false;
        };
        if (result == Result.ACK_TIMEOUT && step == ProjectionStep.READY && !session.imageInFlight()) {
            // No ambiguous ATT write remains. Allow an explicit stop but no further images.
            step = ProjectionStep.NEEDS_STOP;
        } else if (result != Result.CONFIRMED && result != Result.REJECTED) {
            step = ProjectionStep.CLOSED;
        }
        active = null;
        if (notify) listener.accept(result);
    }

    /** Local cancellation only. To exit display mode, first stopProjection and wait for PROJECTION_STOPPED. */
    @Override public void close() {
        checkThread();
        session.close();
    }
}
