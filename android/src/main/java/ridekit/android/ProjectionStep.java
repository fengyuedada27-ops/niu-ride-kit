// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

/** EA52 display mode only. EXTERNAL keeps the original host-managed image path. */
enum ProjectionStep {
    EXTERNAL, START, SETTLING, READY, NEEDS_STOP, DRAIN, STOP, RESET, STOPPED, CLOSED;

    boolean canSend() {
        return this == EXTERNAL || this == READY;
    }

    ProjectionStep start() {
        return this == EXTERNAL || this == STOPPED ? START : this;
    }

    ProjectionStep stop(boolean pendingWrite) {
        return switch (this) {
            case START -> pendingWrite ? DRAIN : STOPPED;
            case SETTLING, READY, NEEDS_STOP -> pendingWrite ? DRAIN : STOP;
            default -> this;
        };
    }

    ProjectionStep afterWrite() {
        return switch (this) {
            case START -> SETTLING;
            case DRAIN -> STOP;
            case STOP -> RESET;
            case RESET -> STOPPED;
            default -> throw new IllegalStateException("No display mode write pending");
        };
    }

    // Complete fixed frames. There is no caller-supplied address, command or value.
    byte[] packet() {
        return switch (this) {
            case START -> new byte[]{0x5a, (byte) 0xa5, 0, 10, 2, 0x77, 0x33, 0x37,
                    0x33, 0x33, 0x33, 0x3f, (byte) 0xc4, (byte) 0x96};
            case STOP -> new byte[]{0x5a, (byte) 0xa5, 0, 10, 2, 0x77, 0x33, 0x37,
                    0x33, 0x33, 0x33, 0x40, (byte) 0xc5, (byte) 0x96};
            case RESET -> new byte[]{0x5a, (byte) 0xa5, 0, 8, 2, 0x43, 0x33, (byte) 0x85,
                    0x33, 0x41, 0x78, (byte) 0x96};
            default -> throw new IllegalStateException("No display mode packet");
        };
    }
}
