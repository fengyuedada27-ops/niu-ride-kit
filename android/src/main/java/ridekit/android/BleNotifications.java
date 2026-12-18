// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.Objects;
import java.util.UUID;

/**
 * One foreground scan or notification connection at a time. Call from the main
 * thread after obtaining permissions. The caller explicitly chooses the device
 * and channel. No pairing, device persistence or characteristic writes.
 */
@SuppressLint("MissingPermission")
public final class BleNotifications implements AutoCloseable {
    public enum State { IDLE, SCANNING, CONNECTING, DISCOVERING, SUBSCRIBING, LISTENING, RETRY }
    public enum Problem { NONE, PERMISSION, UNAVAILABLE, SCAN, CONNECTION, TIMEOUT, CHANNEL, SUBSCRIPTION }

    /** All callbacks run on the main thread. Scan results can repeat. */
    public interface Listener {
        void stateChanged(State state, Problem problem);
        void found(ScanResult result);
        void notification(byte[] bytes);
    }

    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Context context;
    private final BluetoothAdapter adapter;
    private final Listener listener;
    private BluetoothLeScanner scanner;
    private ScanCallback scan;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic channel;
    private BluetoothGattDescriptor subscription;
    private BluetoothDevice target;
    private UUID serviceId, characteristicId;
    private int retriesLeft;
    private State state = State.IDLE;

    public BleNotifications(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = Objects.requireNonNull(listener);
        BluetoothManager manager = context.getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
    }

    private static void checkMain() {
        if (Looper.myLooper() != Looper.getMainLooper()) throw new IllegalStateException("Main thread required");
    }

    private void report(State next, Problem problem) {
        state = next;
        listener.stateChanged(next, problem);
    }

    /** Stops any previous operation. A scan ends after ten seconds or on close/connect. */
    public void startScan() {
        checkMain();
        reset();
        try {
            scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (scanner != null) {
                scan = new ScanCallback() {
                    @Override public void onScanResult(int type, ScanResult result) {
                        main.post(() -> { if (this == scan) listener.found(result); });
                    }
                    @Override public void onScanFailed(int errorCode) {
                        main.post(() -> { if (this == scan) stop(Problem.SCAN); });
                    }
                };
                ScanSettings settings = new ScanSettings.Builder()
                        .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
                scanner.startScan(null, settings, scan);
            }
        } catch (SecurityException denied) {
            stop(Problem.PERMISSION);
            return;
        } catch (IllegalStateException unavailable) {
            stop(Problem.UNAVAILABLE);
            return;
        }
        if (scanner == null) {
            stop(Problem.UNAVAILABLE);
            return;
        }
        main.postDelayed(() -> stop(Problem.NONE), 10_000);
        report(State.SCANNING, Problem.NONE);
    }

    /** At most two retries per explicit connect, after two and four seconds. */
    public void connect(BluetoothDevice device, UUID service, UUID characteristic, boolean reconnect) {
        checkMain();
        Objects.requireNonNull(device);
        Objects.requireNonNull(service);
        Objects.requireNonNull(characteristic);
        reset();
        target = device;
        serviceId = service;
        characteristicId = characteristic;
        retriesLeft = reconnect ? 2 : 0;
        open();
    }

    private void open() {
        try {
            if (adapter == null || !adapter.isEnabled()) {
                stop(Problem.UNAVAILABLE);
                return;
            }
            gatt = target.connectGatt(context, false, callbacks, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException denied) {
            stop(Problem.PERMISSION);
            return;
        } catch (IllegalStateException unavailable) {
            stop(Problem.UNAVAILABLE);
            return;
        }
        if (gatt == null) {
            lost(Problem.CONNECTION);
            return;
        }
        main.postDelayed(timeout, 12_000);
        report(State.CONNECTING, Problem.NONE);
    }

    private final Runnable timeout = () -> lost(Problem.TIMEOUT);

    private void lost(Problem problem) {
        if (retriesLeft == 0) {
            stop(problem);
            return;
        }
        release();
        long delay = retriesLeft-- == 2 ? 2_000L : 4_000L;
        main.postDelayed(this::open, delay);
        report(State.RETRY, problem);
    }

    private void event(BluetoothGatt source, Runnable action) {
        main.post(() -> {
            if (source == gatt && source != null) action.run();
        });
    }

    private final BluetoothGattCallback callbacks = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt g, int status, int next) {
            event(g, () -> {
                if (status != BluetoothGatt.GATT_SUCCESS || next == BluetoothProfile.STATE_DISCONNECTED) {
                    lost(Problem.CONNECTION);
                } else if (state == State.CONNECTING && next == BluetoothProfile.STATE_CONNECTED) {
                    discover(g);
                }
            });
        }

        @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
            event(g, () -> {
                if (state != State.DISCOVERING) return;
                if (status != BluetoothGatt.GATT_SUCCESS) lost(Problem.CONNECTION);
                else subscribe(g);
            });
        }

        @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            event(g, () -> {
                if (state != State.SUBSCRIBING || d != subscription) return;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    stop(Problem.SUBSCRIPTION);
                    return;
                }
                main.removeCallbacks(timeout);
                report(State.LISTENING, Problem.NONE);
            });
        }

        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (value == null) return;
            byte[] copy = value.clone();
            event(g, () -> {
                if (state == State.LISTENING && c == channel) listener.notification(copy);
            });
        }

        @SuppressWarnings("deprecation")
        @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            onCharacteristicChanged(g, c, c.getValue());
        }
    };

    private void discover(BluetoothGatt g) {
        boolean started;
        try {
            started = g.discoverServices();
        } catch (SecurityException denied) {
            stop(Problem.PERMISSION);
            return;
        } catch (IllegalStateException unavailable) {
            stop(Problem.UNAVAILABLE);
            return;
        }
        if (started) report(State.DISCOVERING, Problem.NONE);
        else lost(Problem.CONNECTION);
    }

    @SuppressWarnings("deprecation")
    private void subscribe(BluetoothGatt g) {
        BluetoothGattService service = g.getService(serviceId);
        channel = service == null ? null : service.getCharacteristic(characteristicId);
        subscription = channel == null ? null : channel.getDescriptor(CCCD);
        if (subscription == null || (channel.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0) {
            stop(Problem.CHANNEL);
            return;
        }
        byte[] enable = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
        boolean started;
        try {
            started = g.setCharacteristicNotification(channel, true);
            if (started) {
                if (Build.VERSION.SDK_INT >= 33) {
                    started = g.writeDescriptor(subscription, enable) == BluetoothStatusCodes.SUCCESS;
                } else {
                    started = subscription.setValue(enable) && g.writeDescriptor(subscription);
                }
            }
        } catch (SecurityException denied) {
            stop(Problem.PERMISSION);
            return;
        } catch (IllegalStateException unavailable) {
            stop(Problem.UNAVAILABLE);
            return;
        }
        if (started) report(State.SUBSCRIBING, Problem.NONE);
        else stop(Problem.SUBSCRIPTION);
    }

    private static void cleanup(Runnable operation) {
        try {
            operation.run();
        } catch (SecurityException | IllegalStateException unavailable) {
            // The host may revoke permission or power down the adapter during cleanup.
        }
    }

    private void release() {
        main.removeCallbacksAndMessages(null);
        BluetoothLeScanner previousScanner = scanner;
        ScanCallback previousScan = scan;
        scanner = null;
        scan = null;
        if (previousScanner != null && previousScan != null) {
            cleanup(() -> previousScanner.stopScan(previousScan));
        }
        BluetoothGatt previous = gatt;
        gatt = null;
        channel = null;
        subscription = null;
        if (previous != null) {
            cleanup(previous::disconnect);
            cleanup(previous::close);
        }
    }

    private void reset() {
        release();
        target = null;
        serviceId = characteristicId = null;
        retriesLeft = 0;
        state = State.IDLE;
    }

    private void stop(Problem problem) {
        reset();
        report(State.IDLE, problem);
    }

    /** Cancel the scan, pending retry and active GATT connection. Reusable after close. */
    @Override public void close() {
        checkMain();
        if (state != State.IDLE) stop(Problem.NONE);
    }
}
