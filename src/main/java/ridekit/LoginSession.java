// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

/**
 * In-memory sign-in state for one host. Stores no account data.
 * A result is relevant only to the attempt or signed-in revision that started it.
 */
public final class LoginSession {
    public enum State { SIGNED_OUT, SUBMITTING, SIGNED_IN }

    private State state = State.SIGNED_OUT;
    private long revision;

    public synchronized State state() { return state; }
    public synchronized long revision() { return revision; }

    /** Returns a local revision for matching the host's callback. */
    public synchronized long begin() {
        if (state != State.SIGNED_OUT) throw new IllegalStateException("Sign-in already active");
        state = State.SUBMITTING;
        return ++revision;
    }

    /** False means the result was stale. A failed or cancelled attempt permits retry. */
    public synchronized boolean finish(long attempt, boolean accepted) {
        if (state != State.SUBMITTING || revision != attempt) return false;
        state = accepted ? State.SIGNED_IN : State.SIGNED_OUT;
        revision++;
        return true;
    }

    public synchronized boolean isCurrent(long observed) {
        return state == State.SIGNED_IN && revision == observed;
    }

    /** A delayed expiry must never sign a newer session out. */
    public synchronized boolean expire(long observed) {
        if (!isCurrent(observed)) return false;
        logout();
        return true;
    }

    /** Invalidate pending callbacks. The host owns any persistent sign-in state. */
    public synchronized void logout() {
        state = State.SIGNED_OUT;
        revision++;
    }
}
