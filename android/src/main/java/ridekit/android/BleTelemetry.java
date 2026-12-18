// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;

/**
 * One read cycle, sampled in request order. A null field was explicitly refused.
 * Zero is a returned value. No wheel units, speed multiplier or gear names are inferred.
 */
public final class BleTelemetry {
    public final Integer gearRaw, speedRaw, dashboardSocRaw, bmsSocRaw;
    public final Integer frontPressureRaw, frontTemperatureRaw, rearPressureRaw, rearTemperatureRaw;

    private BleTelemetry(EnumMap<Field, Integer> values) {
        gearRaw = values.get(Field.GEAR);
        speedRaw = values.get(Field.SPEED);
        dashboardSocRaw = values.get(Field.DASHBOARD_SOC);
        bmsSocRaw = values.get(Field.BMS_SOC);
        frontPressureRaw = values.get(Field.FRONT_PRESSURE);
        frontTemperatureRaw = values.get(Field.FRONT_TEMPERATURE);
        rearPressureRaw = values.get(Field.REAR_PRESSURE);
        rearTemperatureRaw = values.get(Field.REAR_TEMPERATURE);
    }

    /** Null for a refusal or a value outside 0..100. */
    public Integer dashboardPercent() { return percent(dashboardSocRaw); }
    public Integer bmsPercent() { return percent(bmsSocRaw); }

    private static Integer percent(Integer raw) {
        return raw != null && raw <= 100 ? raw : null;
    }

    private enum Format {
        U8(1), S8(1), U16(2);
        final int bytes;
        Format(int bytes) { this.bytes = bytes; }

        int decode(ByteBuffer in) {
            return switch (this) {
                case U8 -> in.get() & 255;
                case S8 -> in.get();
                case U16 -> in.getShort() & 65535;
            };
        }
    }

    // Codes and types adapted from BaesTheorem/niu-kqi, data/fields.json (generic).
    // Copyright (c) 2026 Alex Hedtke. See LICENSES/niu-kqi-MIT.txt.
    private enum Field {
        GEAR(0x100001, Format.U8), SPEED(0x100002, Format.U8), DASHBOARD_SOC(0x100006, Format.U8),
        FRONT_PRESSURE(0x41000f, Format.U16), FRONT_TEMPERATURE(0x410010, Format.S8),
        REAR_PRESSURE(0x410013, Format.U16), REAR_TEMPERATURE(0x410014, Format.S8),
        BMS_SOC(0x31001c, Format.U8);

        final int code;
        final Format format;
        Field(int code, Format format) {
            this.code = code;
            this.format = format;
        }
    }

    // Replies carry no addresses or transaction IDs. Only the head may be in flight.
    static final class Read {
        private final ArrayDeque<List<Field>> pending = new ArrayDeque<>();
        private final EnumMap<Field, Integer> values = new EnumMap<>(Field.class);

        Read() {
            pending.add(Arrays.asList(Field.GEAR, Field.SPEED, Field.DASHBOARD_SOC));
            pending.add(Arrays.asList(Field.FRONT_PRESSURE, Field.FRONT_TEMPERATURE,
                    Field.REAR_PRESSURE, Field.REAR_TEMPERATURE));
            pending.add(Arrays.asList(Field.BMS_SOC));
        }

        boolean done() { return pending.isEmpty(); }

        BleTelemetry result() {
            if (!done()) throw new IllegalStateException("Read incomplete");
            return new BleTelemetry(values);
        }

        byte[] addresses() {
            List<Field> batch = pending.getFirst();
            ByteBuffer out = ByteBuffer.allocate(3 * batch.size());
            for (Field field : batch) out.put((byte) (field.code >>> 16)).putShort((short) field.code);
            return out.array();
        }

        byte[] plainRequest() {
            byte[] fields = addresses();
            byte[] frame = new byte[fields.length + 7];
            frame[0] = 0x5a;
            frame[1] = (byte) 0xa5;
            frame[3] = (byte) (fields.length + 3);
            frame[4] = 1;
            for (int i = 0; i < fields.length; i++) frame[5 + i] = (byte) (fields[i] + 0x33);
            frame[frame.length - 2] = checksum(frame);
            frame[frame.length - 1] = (byte) 0x96;
            return frame;
        }

        private static byte checksum(byte[] frame) {
            byte sum = 0;
            for (int i = 0; i < frame.length - 2; i++) sum += frame[i];
            return sum;
        }

        void plainReply(byte[] frame) {
            int n = frame.length;
            if (n < 7 || n > 20 || frame[0] != 0x5a || (frame[1] & 255) != 0xa5
                    || frame[2] != 0 || frame[3] != n - 4 || frame[n - 2] != checksum(frame)
                    || (frame[n - 1] & 255) != 0x96) throw new IllegalArgumentException("Invalid read frame");
            if ((frame[4] & 255) == 0xc1) {
                refused();
                return;
            }
            if ((frame[4] & 255) != 0x81) throw new IllegalArgumentException("Unexpected read opcode");
            byte[] payload = Arrays.copyOfRange(frame, 5, n - 2);
            for (int i = 0; i < payload.length; i++) payload[i] -= 0x33;
            accept(payload, false);
        }

        void accept(byte[] payload, boolean padded) {
            List<Field> batch = pending.getFirst();
            int size = 0;
            for (Field field : batch) size += field.format.bytes;
            if (payload.length != (padded ? 16 : size)) throw new IllegalArgumentException("Invalid read length");
            for (int i = size; i < payload.length; i++)
                if (payload[i] != 0) throw new IllegalArgumentException("Invalid read padding");
            ByteBuffer in = ByteBuffer.wrap(payload);
            for (Field field : batch) values.put(field, field.format.decode(in));
            pending.removeFirst();
        }

        // Split only an explicit refusal. Never guess which request timed out.
        void refused() {
            List<Field> batch = pending.removeFirst();
            if (batch.size() == 1) return;
            int middle = batch.size() / 2;
            pending.addFirst(batch.subList(middle, batch.size()));
            pending.addFirst(batch.subList(0, middle));
        }
    }
}
