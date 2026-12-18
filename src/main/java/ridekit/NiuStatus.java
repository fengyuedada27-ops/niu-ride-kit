// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

import java.util.function.Consumer;

/**
 * Display flags and dashboard charge from the known 18-byte status response. Only feed replies
 * from this specific poll. The wire format does not identify the requested fields.
 */
public final class NiuStatus {
    private static final int FRAME_SIZE = 25;
    private static final byte[] HEADER = {0x5a, (byte) 0xa5, 0, 21, (byte) 0x81};

    /** Null when the ACC nibble has no known mapping. */
    public final Boolean ignitionOn;
    public final boolean alarmSoundOn;

    /** Dashboard SOC as returned. A percentage is only meaningful in 0..100. */
    public final int dashboardSocRaw;

    private NiuStatus(int acc, int alarm, int soc) {
        int low = acc & 15;
        ignitionOn = low == 1 ? Boolean.TRUE : low == 2 ? Boolean.FALSE : null;
        alarmSoundOn = (alarm & 0x20) == 0;
        dashboardSocRaw = soc & 255;
    }

    public Integer dashboardPercent() { return dashboardSocRaw <= 100 ? dashboardSocRaw : null; }

    /** Accepts one complete, unencrypted status frame. Invalid input returns null. */
    public static NiuStatus decode(byte[] frame) {
        if (frame == null || frame.length != FRAME_SIZE || (frame[24] & 255) != 0x96) return null;
        for (int i = 0; i < HEADER.length; i++) {
            if (frame[i] != HEADER[i]) return null;
        }
        int sum = 0;
        for (int i = 0; i < 23; i++) sum += frame[i] & 255;
        if ((sum & 255) != (frame[23] & 255)) return null;
        // Status words start at payload offsets 0 and 4. Dashboard SOC follows 4+4+4+2 bytes.
        return new NiuStatus(frame[8] - 0x33, frame[10] - 0x33, frame[19] - 0x33);
    }

    /** One bounded stream per connection. Call reset on disconnect or a gap. */
    public static final class Decoder {
        private final byte[] frame = new byte[FRAME_SIZE];
        private int size;

        public void reset() { size = 0; }

        /** Handles partial and concatenated notifications, resynchronizing after malformed input. */
        public void append(byte[] bytes, Consumer<NiuStatus> received) {
            for (byte b : bytes) {
                if (size < HEADER.length && b != HEADER[size]) {
                    size = 0;
                    if (b != HEADER[0]) continue;
                }
                frame[size++] = b;
                if (size != FRAME_SIZE) continue;
                NiuStatus status = decode(frame);
                size = 0;
                if (status != null) {
                    received.accept(status);
                } else {
                    // A truncated frame may have swallowed part of the next valid header.
                    for (int start = 1; start < FRAME_SIZE; start++) {
                        int count = FRAME_SIZE - start;
                        int matched = 0;
                        while (matched < Math.min(count, HEADER.length)
                                && frame[start + matched] == HEADER[matched]) matched++;
                        if (matched == Math.min(count, HEADER.length)) {
                            System.arraycopy(frame, start, frame, 0, count);
                            size = count;
                            break;
                        }
                    }
                }
            }
        }
    }
}
