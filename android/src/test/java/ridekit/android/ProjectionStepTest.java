// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import java.util.HexFormat;
import static ridekit.android.ProjectionStep.*;

public final class ProjectionStepTest {
    public static void main(String[] args) {
        check(EXTERNAL.canSend() && EXTERNAL.stop(false) == EXTERNAL, "Do not stop a host session");
        check(EXTERNAL.start() == START && START.afterWrite() == SETTLING, "Start sequence");
        check(START.stop(false) == STOPPED, "Unsubmitted start must not send exit packets");
        check(START.stop(true) == DRAIN && SETTLING.stop(false) == STOP, "Stop during startup");
        check(READY.canSend() && READY.stop(true) == DRAIN, "Drain an image write");
        check(READY.stop(false) == STOP && NEEDS_STOP.stop(false) == STOP, "Stop without a pending write");
        check(DRAIN.afterWrite() == STOP && STOP.afterWrite() == RESET && RESET.afterWrite() == STOPPED,
                "Stop and reset must be serialized");
        check(STOPPED.start() == START, "Restart after reset");
        for (var step : values()) {
            if (step != EXTERNAL && step != READY) check(!step.canSend(), "Unexpected image window");
            if (step != EXTERNAL && step != STOPPED) check(step.start() == step, "Repeated start");
            if (step == DRAIN || step == STOP || step == RESET || step == STOPPED || step == CLOSED) {
                check(step.stop(false) == step && step.stop(true) == step, "Repeated stop");
            }
        }
        checkPacket(START, "5a a5 00 0a 02 77 33 37 33 33 33 3f c4 96");
        checkPacket(STOP, "5a a5 00 0a 02 77 33 37 33 33 33 40 c5 96");
        checkPacket(RESET, "5a a5 00 08 02 43 33 85 33 41 78 96");
        System.out.println("Projection transitions and fixed packets passed");
    }

    private static void checkPacket(ProjectionStep step, String expected) {
        byte[] first = step.packet();
        first[0] = 0;
        check(HexFormat.ofDelimiter(" ").formatHex(step.packet()).equals(expected), "Wrong packet for " + step);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
