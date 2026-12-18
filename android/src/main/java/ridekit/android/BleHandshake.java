// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/** One instrument handshake. No long-term credential or general encryption API is retained. */
final class BleHandshake implements AutoCloseable {
    private enum Phase { NEW, FIRST, SECOND, FINAL, READY, CLOSED }
    private final SecureRandom random = new SecureRandom();
    private final byte[] challenge = new byte[4];
    private final boolean ea51;
    private Phase phase = Phase.NEW;
    private byte[] firstBlock, session;

    BleHandshake(boolean ea51) {
        this.ea51 = ea51;
    }

    boolean ready() { return phase == Phase.READY; }

    byte[] begin(byte[] supplied) throws GeneralSecurityException {
        if (phase != Phase.NEW) throw new IllegalStateException("Handshake already used");
        if (supplied == null || supplied.length != 16) throw new IllegalArgumentException("Expected 16 key bytes");
        byte[] block = new byte[16];
        try {
            random.nextBytes(challenge);
            ByteBuffer.wrap(block).put(challenge).putInt(seconds() + 31 * 86_400);
            seal(block);
            byte[] request = encode(0x34, 1, supplied, block);
            firstBlock = Arrays.copyOfRange(request, 3, 19);
            phase = Phase.FIRST;
            return request;
        } finally {
            wipe(block);
        }
    }

    /** Returns the next request, or null only after the last response was verified. */
    byte[] receive(byte[] frame) throws GeneralSecurityException {
        byte[] plain = null;
        byte[] block = new byte[16];
        try {
            switch (phase) {
                case FIRST -> {
                    plain = decode(frame, 0xb4, 1, firstBlock);
                    verifyChallenge(plain);
                    session = plain.clone();
                    wipe(firstBlock);
                    firstBlock = null;
                    random.nextBytes(challenge);
                    ByteBuffer.wrap(block).put(plain, 4, 4).put(challenge);
                    seal(block);
                    phase = Phase.SECOND;
                    return encode(0x14, 0, session, block);
                }
                case SECOND -> {
                    plain = decode(frame, 0x94, 0, session);
                    verifyChallenge(plain);
                    wipe(challenge);
                    int now = seconds();
                    ByteBuffer.wrap(block).putInt(15).putInt(now).putInt(now + 60).putInt(15);
                    phase = Phase.FINAL;
                    return encode(0x05, 0, session, block);
                }
                case FINAL -> {
                    plain = decode(frame, 0x85, 0, session);
                    if (ByteBuffer.wrap(plain).getInt() != 15) throw rejected();
                    phase = Phase.READY;
                    return null;
                }
                default -> throw new IllegalStateException("No response expected");
            }
        } catch (GeneralSecurityException | IllegalArgumentException failure) {
            close();
            throw failure;
        } finally {
            wipe(block);
            wipe(plain);
        }
    }

    byte[] keepAlive(byte[] request) throws GeneralSecurityException {
        if (!ready()) throw new IllegalStateException("Handshake incomplete");
        byte[] block = decode(request, 0x25, 0, session);
        try {
            Arrays.fill(block, 4, block.length, (byte) 0);
            return encode(0xa5, 0, session, block);
        } finally {
            wipe(block);
        }
    }

    // EA51 uses one encrypted block for each of the fixed telemetry groups.
    byte[] telemetryRequest(BleTelemetry.Read read) throws GeneralSecurityException {
        if (!ready()) throw new IllegalStateException("Handshake incomplete");
        if (!ea51) return read.plainRequest();
        byte[] block = Arrays.copyOf(read.addresses(), 16);
        try {
            return encode(0x21, 0, session, block);
        } finally {
            wipe(block);
        }
    }

    void telemetryReply(BleTelemetry.Read read, byte[] frame) throws GeneralSecurityException {
        if (!ready()) throw new IllegalStateException("Handshake incomplete");
        if (!ea51) {
            read.plainReply(frame);
            return;
        }
        if (frame.length != 20 || frame[0] != 1 || frame[2] != 0 || frame[19] != sum(frame)) throw rejected();
        int op = frame[1] & 255;
        if (op == 0xe1 || op == 0xc1) {
            read.refused();
            return;
        }
        byte[] block = decode(frame, 0xa1, 0, session);
        try {
            read.accept(block, true);
        } finally {
            wipe(block);
        }
    }

    private static int seconds() { return (int) (System.currentTimeMillis() / 1000L); }

    private static int crc(byte[] block) {
        int value = 0xffff;
        for (int i = 0; i < 14; i++) {
            value ^= block[i] & 255;
            for (int bit = 0; bit < 8; bit++) value = (value >>> 1) ^ ((value & 1) == 0 ? 0 : 0xa1e8);
        }
        return value;
    }

    private static void seal(byte[] block) {
        ByteBuffer.wrap(block).putShort(14, (short) crc(block));
    }

    private void verifyChallenge(byte[] block) {
        int expected = crc(block);
        int actual = ByteBuffer.wrap(block).getShort(14) & 0xffff;
        boolean folded = ea51 && actual == ((expected >>> 8) | (expected & 255));
        int difference = 0;
        for (int i = 0; i < challenge.length; i++) difference |= challenge[i] ^ block[i];
        if (difference != 0 || (actual != expected && !folded)) throw rejected();
    }

    private static IllegalArgumentException rejected() {
        return new IllegalArgumentException("Invalid instrument response");
    }

    private static byte sum(byte[] frame) {
        byte total = 0;
        for (int i = 0; i < 19; i++) total += frame[i];
        return total;
    }

    // The existing instrument protocol specifies exactly one AES block per authentication packet.
    private static Cipher cipher(int mode, byte[] material) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(mode, new SecretKeySpec(material, "AES"));
        return cipher;
    }

    private static byte[] encode(int op, int flag, byte[] material, byte[] block) throws GeneralSecurityException {
        byte[] frame = new byte[20];
        frame[0] = 1;
        frame[1] = (byte) op;
        frame[2] = (byte) flag;
        cipher(Cipher.ENCRYPT_MODE, material).doFinal(block, 0, 16, frame, 3);
        frame[19] = sum(frame);
        return frame;
    }

    private static byte[] decode(byte[] frame, int op, int flag, byte[] material) throws GeneralSecurityException {
        if (frame == null || frame.length != 20 || frame[0] != 1 || (frame[1] & 255) != op
                || frame[2] != flag || frame[19] != sum(frame)) throw rejected();
        return cipher(Cipher.DECRYPT_MODE, material).doFinal(frame, 3, 16);
    }

    static void wipe(byte[] data) {
        if (data != null) Arrays.fill(data, (byte) 0);
    }

    @Override public void close() {
        phase = Phase.CLOSED;
        wipe(firstBlock);
        wipe(challenge);
        wipe(session);
        firstBlock = session = null;
    }
}
