// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

/** Generated in memory on each run. No device, network, saved keys or captured frames. */
public final class BleHandshakeTest {
    private static final SecureRandom RANDOM = new SecureRandom();

    public static void main(String[] args) throws Exception {
        roundTrip(false, false);
        roundTrip(true, false);
        roundTrip(true, true);
        rejectInvalid();
        System.out.println("BLE handshake, keepalive and rejection checks passed");
    }

    private static void roundTrip(boolean legacy, boolean folded) throws Exception {
        BleHandshake auth = new BleHandshake(legacy);
        try (auth) {
            byte[] supplied = randomBlock();
            byte[] first = auth.begin(supplied);
            byte[] challenge = open(first, 0x34, 1, supplied);
            Arrays.fill(supplied, (byte) 0);
            check(crc(challenge) == readCrc(challenge), "Initial CRC");
            byte[] material = randomBlock();
            System.arraycopy(challenge, 0, material, 0, 4);
            seal(material, folded);
            byte[] second = auth.receive(reply(0xb4, 1, Arrays.copyOfRange(first, 3, 19), material));
            byte[] plain = open(second, 0x14, 0, material);
            check(crc(plain) == readCrc(plain), "Challenge CRC");
            check(ByteBuffer.wrap(plain).getInt() == ByteBuffer.wrap(material).getInt(4), "Peer challenge");

            byte[] proof = randomBlock();
            System.arraycopy(plain, 4, proof, 0, 4);
            seal(proof, folded);
            byte[] third = auth.receive(reply(0x94, 0, material, proof));
            ByteBuffer window = ByteBuffer.wrap(open(third, 0x05, 0, material));
            check(window.getInt(0) == 15 && window.getInt(12) == 15
                    && window.getInt(8) - window.getInt(4) == 60, "Time window");
            check(!auth.ready(), "Premature success");
            byte[] accepted = ByteBuffer.allocate(16).putInt(15).array();
            check(auth.receive(reply(0x85, 0, material, accepted)) == null && auth.ready(), "Final response");

            if (legacy) encryptedRead(auth, material);

            byte[] ping = randomBlock();
            byte[] pong = open(auth.keepAlive(reply(0x25, 0, material, ping)), 0xa5, 0, material);
            Arrays.fill(ping, 4, 16, (byte) 0);
            check(Arrays.equals(ping, pong), "Unexpected keepalive body");
        }
        check(!auth.ready(), "Closed session reused");
    }

    private static void encryptedRead(BleHandshake auth, byte[] material) throws Exception {
        var read = new BleTelemetry.Read();
        byte[] request = open(auth.telemetryRequest(read), 0x21, 0, material);
        check(Arrays.equals(request, Arrays.copyOf(new byte[]{16, 0, 1, 16, 0, 2, 16, 0, 6}, 16)),
                "Unexpected encrypted read");
        byte[] dashboard = Arrays.copyOf(new byte[]{2, 25, 61}, 16);
        dashboard[3] = 1;
        for (byte[] bad : new byte[][]{reply(0xa1, 0, material, dashboard), reply(0xa1, 1, material, new byte[16]),
                reply(0x81, 0, material, new byte[16])}) {
            try {
                auth.telemetryReply(read, bad);
                throw new AssertionError("Invalid encrypted read accepted");
            } catch (IllegalArgumentException expected) {
                check(Arrays.equals(request, open(auth.telemetryRequest(read), 0x21, 0, material)), "Read shifted");
            }
        }
        dashboard[3] = 0;
        auth.telemetryReply(read, reply(0xa1, 0, material, dashboard));
        auth.telemetryReply(read, reply(0xa1, 0, material, Arrays.copyOf(new byte[]{1, 3, -2, 1, 5, 21}, 16)));
        auth.telemetryReply(read, reply(0xe1, 0, material, new byte[16]));
        BleTelemetry data = read.result();
        check(data.speedRaw == 25 && data.dashboardPercent() == 61 && data.bmsSocRaw == null
                && data.frontPressureRaw == 259 && data.frontTemperatureRaw == -2, "Encrypted snapshot");
    }

    private static void rejectInvalid() throws Exception {
        for (int fault = 0; fault < 6; fault++) {
            try (BleHandshake auth = new BleHandshake(false)) {
                byte[] supplied = randomBlock();
                byte[] first = auth.begin(supplied);
                byte[] plain = open(first, 0x34, 1, supplied);
                if (fault == 0) plain[0] ^= 1;
                seal(plain, false);
                if (fault == 1) plain[14] ^= 1;
                if (fault == 2) {
                    if (plain[14] == 0) { plain[8]++; seal(plain, false); }
                    seal(plain, true);
                }
                byte[] response = reply(fault == 3 ? 0x94 : 0xb4, fault == 4 ? 0 : 1,
                        Arrays.copyOfRange(first, 3, 19), plain);
                if (fault == 5) response[19] ^= 1;
                try {
                    auth.receive(response);
                    throw new AssertionError("Invalid response accepted");
                } catch (IllegalArgumentException expected) {
                    check(!auth.ready(), "Failed session ready");
                }
            }
        }
    }

    private static byte[] randomBlock() {
        byte[] block = new byte[16];
        RANDOM.nextBytes(block);
        return block;
    }

    private static int crc(byte[] bytes) {
        int value = 0xffff;
        for (int bit = 0; bit < 112; bit++) {
            int input = bytes[bit / 8] >>> (bit % 8);
            value = (value >>> 1) ^ (((value ^ input) & 1) == 0 ? 0 : 0xa1e8);
        }
        return value;
    }

    private static int readCrc(byte[] block) { return ByteBuffer.wrap(block).getShort(14) & 65535; }

    private static void seal(byte[] block, boolean folded) {
        int value = crc(block);
        ByteBuffer.wrap(block).putShort(14, (short) (folded ? (value | (value >>> 8)) & 255 : value));
    }

    private static byte[] reply(int op, int flag, byte[] key, byte[] body) throws Exception {
        var cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
        byte[] frame = ByteBuffer.allocate(20).put((byte) 1).put((byte) op).put((byte) flag)
                .put(cipher.doFinal(body)).array();
        for (int i = 0; i < 19; i++) frame[19] += frame[i];
        return frame;
    }

    private static byte[] open(byte[] frame, int op, int flag, byte[] key) throws Exception {
        byte sum = 0;
        for (int i = 0; i < 19; i++) sum += frame[i];
        check(frame.length == 20 && frame[0] == 1 && (frame[1] & 255) == op
                && frame[2] == flag && frame[19] == sum, "Request envelope");
        var cipher = Cipher.getInstance("AES/ECB/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        return cipher.doFinal(frame, 3, 16);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
