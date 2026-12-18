// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class CommunicationTest {
    public static void main(String[] args) {
        sessionLifetime();
        invalidResponses();
        fragmentedResponses();
        System.out.println("3 session and notification checks passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void sessionLifetime() {
        var session = new LoginSession();
        long first = session.begin();
        try {
            session.begin();
            throw new AssertionError("Parallel login accepted");
        } catch (IllegalStateException expected) {
            check(session.state() == LoginSession.State.SUBMITTING, "Lost pending submission");
        }
        check(session.finish(first, false), "Failure ignored");
        long second = session.begin();
        check(!session.finish(first, true), "Old response accepted after retry");
        session.logout();
        check(!session.finish(second, true), "Late response accepted after logout");
        check(session.finish(session.begin(), true), "Login failed");
        long signedIn = session.revision();
        check(session.isCurrent(signedIn), "Missing active session");
        session.logout();
        session.finish(session.begin(), true);
        check(!session.expire(signedIn), "Old expiry affected a new session");
        check(session.expire(session.revision()), "Current expiry ignored");
        check(session.state() == LoginSession.State.SIGNED_OUT, "Session survived expiry");
    }

    // Synthetic status values, with no identifiers or captured input.
    private static byte[] sample(int ignition, boolean sound) {
        byte[] frame = new byte[25];
        frame[0] = 0x5a;
        frame[1] = (byte) 0xa5;
        frame[3] = 21;
        frame[4] = (byte) 0x81;
        Arrays.fill(frame, 5, 23, (byte) 0x33);
        frame[8] += (byte) ignition;
        if (!sound) frame[10] += 0x20;
        for (int i = 0; i < 23; i++) frame[23] += frame[i];
        frame[24] = (byte) 0x96;
        return frame;
    }

    private static void invalidResponses() {
        byte[] valid = sample(1, true);
        for (int raw : new int[]{0, 77, 100, 101, 255}) {
            byte[] soc = valid.clone();
            soc[19] += (byte) raw;
            soc[23] += (byte) raw;
            NiuStatus decoded = NiuStatus.decode(soc);
            check(decoded.dashboardSocRaw == raw, "Wrong dashboard offset");
            check(raw <= 100 ? decoded.dashboardPercent() == raw : decoded.dashboardPercent() == null,
                    "Invalid percentage conversion");
        }
        check(NiuStatus.decode(null) == null, "Null frame accepted");
        check(NiuStatus.decode(Arrays.copyOf(valid, 24)) == null, "Short frame accepted");
        for (int i = 0; i < valid.length; i++) {
            byte[] broken = valid.clone();
            broken[i] ^= 1;
            check(NiuStatus.decode(broken) == null, "Bad byte at " + i);
        }
        byte[] unrelated = valid.clone();
        unrelated[4] = 0;
        unrelated[23] -= valid[4];
        check(NiuStatus.decode(unrelated) == null, "Different response type accepted");
        check(NiuStatus.decode(sample(7, false)).ignitionOn == null, "Unknown state guessed");
    }

    private static void fragmentedResponses() {
        var decoder = new NiuStatus.Decoder();
        List<NiuStatus> out = new ArrayList<>();
        byte[] on = sample(1, true), off = sample(2, false);
        for (int i = 1; i < on.length; i++) {
            decoder.append(Arrays.copyOf(on, i), out::add);
            check(out.isEmpty(), "Premature notification");
            decoder.append(Arrays.copyOfRange(on, i, on.length), out::add);
            check(out.size() == 1 && out.get(0).ignitionOn && out.get(0).alarmSoundOn, "Split " + i);
            out.clear();
        }
        decoder.append(Arrays.copyOf(on, 12), out::add);
        decoder.reset();
        decoder.append(Arrays.copyOfRange(on, 12, on.length), out::add);
        check(out.isEmpty(), "Crossed a connection boundary");
        decoder.append(Arrays.copyOf(on, 19), out::add);
        byte[] combined = Arrays.copyOf(off, off.length + on.length);
        System.arraycopy(on, 0, combined, off.length, on.length);
        decoder.append(combined, out::add);
        check(out.size() == 2 && !out.get(0).ignitionOn && !out.get(0).alarmSoundOn
                && out.get(1).ignitionOn, "Recovery or coalescing failed");
    }
}
