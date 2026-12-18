// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * One 345 x 255 JPEG for a compatible unencrypted instrument image channel.
 * Not thread-safe. Serialize submissions and notifications on the same queue.
 * The caller owns the connection, pacing and timeouts.
 */
public final class BleJpegTransfer {
    public static final int WIDTH = 345, HEIGHT = 255;
    public enum Stage { PREPARE, METADATA, IMAGE, COMPLETE, REJECTED }
    public enum Ack { IGNORED, NEXT, COMPLETE, REJECTED }

    private final byte[] jpeg;
    private final int capacity, count, checksum;
    private Stage stage = Stage.PREPARE;
    private int index;
    private boolean awaitingAck;
    private final byte[] reply = new byte[27];
    private int buffered;

    /**
     * Supply a complete JPEG at the required dimensions and the negotiated ATT MTU.
     * Only the image markers are checked here. The host is responsible for image size.
     */
    public BleJpegTransfer(byte[] image, int mtu) {
        if (mtu < 26 || mtu > 517) throw new IllegalArgumentException("Expected ATT MTU 26..517");
        if (image == null || image.length < 4 || (image[0] & 255) != 0xff || (image[1] & 255) != 0xd8
                || (image[image.length - 2] & 255) != 0xff || (image[image.length - 1] & 255) != 0xd9) {
            throw new IllegalArgumentException("Expected a complete JPEG");
        }
        // 3 ATT bytes, 7 envelope bytes, 8 bytes of fragment metadata.
        capacity = Math.min(494, mtu - 18);
        count = 1 + (image.length - 1) / capacity;
        if (count > 0xffff) throw new IllegalArgumentException("Too many JPEG chunks");
        jpeg = image.clone();
        int sum = 0;
        for (byte b : jpeg) sum += b & 255;
        checksum = sum & 0xffff;
    }

    public Stage stage() { return stage; }
    public boolean awaitingAck() { return awaitingAck; }
    public int chunkCount() { return count; }

    /** Preparation, metadata and the last fragment use an ATT write with response. */
    public boolean needsWriteResponse() {
        requireReady();
        return stage != Stage.IMAGE || index == count - 1;
    }

    /** Returns a fresh copy of the next packet. A failed submission does not consume it. */
    public byte[] packet() {
        requireReady();
        int offset = index * capacity;
        int size = Math.min(capacity, jpeg.length - offset);
        int length = switch (stage) {
            case PREPARE -> 10;
            case METADATA -> 16;
            case IMAGE -> 8 + size;
            default -> throw new IllegalStateException("Transfer ended");
        };
        ByteBuffer frame = ByteBuffer.allocate(length + 7);
        frame.putShort((short) 0x5aa5).putShort((short) (length + 3)).put((byte) 0x0d);
        switch (stage) {
            case PREPARE -> frame.putInt(0x12010101).putShort((short) count)
                    .putShort((short) 0).putShort((short) checksum);
            case METADATA -> frame.putInt(0x12020101).putShort((short) WIDTH).putShort((short) HEIGHT)
                    .putInt(jpeg.length).putInt(0x00010000);
            case IMAGE -> frame.putShort((short) 0x1203).putInt(index)
                    .putShort((short) size).put(jpeg, offset, size);
            default -> throw new IllegalStateException("Transfer ended");
        }
        frame.put(sum8(frame.array())).put((byte) 0x96);
        return frame.array();
    }

    /** Call once after the transport accepts the current packet. */
    public void submitted() {
        awaitingAck = needsWriteResponse();
        if (stage == Stage.IMAGE) index++;
        buffered = 0;
    }

    private void requireReady() {
        if (awaitingAck || stage == Stage.COMPLETE || stage == Stage.REJECTED) {
            throw new IllegalStateException("No packet ready");
        }
    }

    private static byte sum8(byte[] frame) {
        int sum = 0;
        for (int i = 0; i < frame.length - 2; i++) sum += frame[i] & 255;
        return (byte) sum;
    }

    /**
     * Feed notifications from the selected image channel, including split replies.
     * At most one stage can be acknowledged per submission. Never carry surplus
     * bytes into a stage whose final packet has not yet been sent.
     */
    public Ack appendAck(byte[] bytes) {
        if (!awaitingAck || bytes == null) return Ack.IGNORED;
        for (byte b : bytes) {
            if (buffered == 0 && b != 0x5a) continue;
            reply[buffered++] = b;
            if ((buffered == 2 && b != (byte) 0xa5) || (buffered == 3 && b != 0)
                    || (buffered == 4 && (b < 5 || b > reply.length - 4))) {
                buffered = b == 0x5a ? 1 : 0;
                continue;
            }
            if (buffered >= 4 && buffered == 4 + reply[3]) {
                Ack result = acknowledge(Arrays.copyOf(reply, buffered));
                buffered = 0;
                if (result != Ack.IGNORED) return result;
            }
        }
        return Ack.IGNORED;
    }

    /** Accepts a complete image acknowledgement, including its envelope and checksum. */
    public Ack acknowledge(byte[] frame) {
        if (!awaitingAck || frame == null || frame.length < 9 || frame.length > 27) return Ack.IGNORED;
        ByteBuffer in = ByteBuffer.wrap(frame);
        if (in.getShort() != (short) 0x5aa5 || in.getShort() != frame.length - 4
                || in.get() != (byte) 0x8d || frame[frame.length - 1] != (byte) 0x96
                || frame[frame.length - 2] != sum8(frame) || in.get() != 0x12) return Ack.IGNORED;
        int expected = stage == Stage.PREPARE ? 1 : stage == Stage.METADATA ? 2 : 3;
        if (in.get() != expected) return Ack.IGNORED;

        boolean ok;
        if (frame.length == 9 || frame.length == 10) {
            ok = frame.length == 9 || in.get() == 0;
        } else if (stage == Stage.IMAGE) {
            // Extended replies must refer to this image's last fragment.
            if (frame.length != 27 || in.getInt() != count - 1) return Ack.IGNORED;
            ok = true;
            while (in.position() < frame.length - 2) {
                if (in.get() != 0) ok = false;
            }
        } else {
            ok = false;
        }
        awaitingAck = false;
        if (!ok) {
            stage = Stage.REJECTED;
            return Ack.REJECTED;
        }
        if (stage == Stage.IMAGE) {
            stage = Stage.COMPLETE;
            return Ack.COMPLETE;
        }
        stage = stage == Stage.PREPARE ? Stage.METADATA : Stage.IMAGE;
        return Ack.NEXT;
    }
}
