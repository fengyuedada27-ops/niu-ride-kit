// SPDX-License-Identifier: AGPL-3.0-only
package ridekit;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import javax.imageio.ImageIO;

import static ridekit.BleJpegTransfer.Ack;
import static ridekit.BleJpegTransfer.Stage;

public final class BleJpegTransferTest {
    public static void main(String[] args) throws IOException {
        byte[] image = syntheticJpeg();
        for (int mtu : new int[]{26, 64, 185, 247, 512, 517}) checkTransfer(image, mtu);
        checkNotificationStream(image);
        checkRejection(image);
        checkBounds(image);
        System.out.println("4 BLE JPEG checks passed");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static byte[] syntheticJpeg() throws IOException {
        var bitmap = new BufferedImage(345, 255, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < 255; y++) {
            for (int x = 0; x < 345; x++) bitmap.setRGB(x, y, (x << 8) | y);
        }
        var out = new ByteArrayOutputStream();
        check(ImageIO.write(bitmap, "jpeg", out), "JPEG encoder unavailable");
        return out.toByteArray();
    }

    private static byte sum(byte[] packet) {
        byte n = 0;
        for (int i = 0; i < packet.length - 2; i++) n += packet[i];
        return n;
    }

    private static byte[] reply(int stage, Integer result, Integer last) {
        int size = last != null ? 27 : result != null ? 10 : 9;
        var b = ByteBuffer.allocate(size);
        b.putShort((short) 0x5aa5).putShort((short) (size - 4)).put((byte) 0x8d);
        b.put((byte) 0x12).put((byte) stage);
        if (last != null) b.putInt(last);
        if (result != null) b.put(size - 3, result.byteValue());
        b.put(size - 2, sum(b.array())).put(size - 1, (byte) 0x96);
        return b.array();
    }

    private static ByteBuffer packet(BleJpegTransfer tx, int stage, int mtu) {
        byte[] p = tx.packet();
        check(p.length <= mtu - 3 && p.length <= 512, "Exceeds ATT limits");
        var b = ByteBuffer.wrap(p);
        check(b.getShort() == 0x5aa5 && b.getShort() == p.length - 4 && b.get() == 0x0d, "Envelope");
        check(p[p.length - 2] == sum(p) && p[p.length - 1] == (byte) 0x96, "Checksum");
        check(b.get() == 0x12 && b.get() == stage, "Wrong stage");
        b.limit(p.length - 2);
        return b;
    }

    private static void checkTransfer(byte[] image, int mtu) {
        byte[] input = image.clone();
        var tx = new BleJpegTransfer(input, mtu);
        Arrays.fill(input, (byte) 0);
        int count = tx.chunkCount();
        check(count == 1 + (image.length - 1) / Math.min(494, mtu - 18), "Wrong count");
        byte[] prepare = reply(1, 0, null);
        check(tx.acknowledge(prepare) == Ack.IGNORED, "Accepted early reply");
        check(tx.needsWriteResponse(), "Preparation requires a write response");
        var header = packet(tx, 1, mtu);
        int total = 0;
        for (byte b : image) total += b & 255;
        check(header.getShort() == 0x0101 && (header.getShort() & 65535) == count
                && header.getShort() == 0 && header.getShort() == (short) total, "Preparation");
        tx.submitted();
        byte[] bad = prepare.clone();
        bad[bad.length - 2] ^= 1;
        check(tx.acknowledge(bad) == Ack.IGNORED && tx.awaitingAck(), "Corrupt reply accepted");
        check(tx.acknowledge(prepare) == Ack.NEXT && tx.stage() == Stage.METADATA, "Prepare ack");
        check(tx.needsWriteResponse(), "Metadata requires a write response");
        var meta = packet(tx, 2, mtu);
        check(meta.getShort() == 0x0101 && meta.getShort() == 345 && meta.getShort() == 255
                && meta.getInt() == image.length && meta.getInt() == 0x10000, "Metadata");
        tx.submitted();
        check(tx.acknowledge(prepare) == Ack.IGNORED, "Old stage accepted");
        check(tx.acknowledge(reply(2, null, null)) == Ack.NEXT, "Metadata ack");
        var recovered = new ByteArrayOutputStream();
        for (int i = 0; i < count; i++) {
            check(tx.needsWriteResponse() == (i == count - 1), "Wrong fragment write type");
            var chunk = packet(tx, 3, mtu);
            check(chunk.getInt() == i && chunk.getShort() == chunk.remaining(), "Chunk layout");
            recovered.write(chunk.array(), chunk.position(), chunk.remaining());
            check(tx.acknowledge(reply(3, 0, null)) == Ack.IGNORED, "Premature completion");
            tx.submitted();
        }
        check(Arrays.equals(image, recovered.toByteArray()), "JPEG changed");
        check(tx.acknowledge(reply(3, 0, count)) == Ack.IGNORED, "Wrong final index");
        byte[] last = mtu == 26 ? reply(3, 0, null) : reply(3, 0, count - 1);
        check(tx.acknowledge(last) == Ack.COMPLETE && tx.stage() == Stage.COMPLETE, "Completion");
        check(tx.acknowledge(last) == Ack.IGNORED, "Duplicate completion");
    }

    private static void checkNotificationStream(byte[] image) {
        byte[] prepare = reply(1, 0, null);
        byte[] meta = reply(2, 0, null);
        byte[] damaged = prepare.clone();
        damaged[damaged.length - 2] ^= 1;
        for (int split = 1; split < prepare.length; split++) {
            var tx = new BleJpegTransfer(image, 185);
            tx.submitted();
            var input = new ByteArrayOutputStream();
            input.writeBytes(new byte[]{0x5a, 0x5a, (byte) 0xa5, 0, (byte) 0xff});
            input.writeBytes(damaged);
            input.write(prepare, 0, split);
            check(tx.appendAck(input.toByteArray()) == Ack.IGNORED && tx.awaitingAck(), "Partial reply accepted");
            input.reset();
            input.write(prepare, split, prepare.length - split);
            input.writeBytes(meta);
            check(tx.appendAck(input.toByteArray()) == Ack.NEXT, "Split response lost");
            tx.submitted();
            check(tx.appendAck(prepare) == Ack.IGNORED && tx.awaitingAck(), "Stale response advanced stage");
            check(tx.appendAck(meta) == Ack.NEXT, "Metadata response lost");
            while (!tx.awaitingAck()) tx.submitted();
            byte[] last = reply(3, 0, tx.chunkCount() - 1);
            check(tx.appendAck(Arrays.copyOf(last, 23)) == Ack.IGNORED, "Short final reply accepted");
            check(tx.appendAck(Arrays.copyOfRange(last, 23, last.length)) == Ack.COMPLETE, "Final response lost");
        }
    }

    private static void checkRejection(byte[] image) {
        var tx = new BleJpegTransfer(image, 185);
        tx.submitted();
        tx.acknowledge(reply(1, null, null));
        tx.submitted();
        tx.acknowledge(reply(2, 0, null));
        while (!tx.awaitingAck()) tx.submitted();
        check(tx.acknowledge(reply(3, 1, tx.chunkCount() - 1)) == Ack.REJECTED, "Bad result accepted");
        try {
            tx.packet();
            throw new AssertionError("Sent after rejection");
        } catch (IllegalStateException expected) {
            check(tx.stage() == Stage.REJECTED, "Rejection not terminal");
        }
    }

    private static void checkBounds(byte[] image) {
        for (int mtu : new int[]{0, 23, 25, 518}) {
            try {
                new BleJpegTransfer(image, mtu);
                throw new AssertionError("Bad MTU accepted");
            } catch (IllegalArgumentException expected) {
                // Invalid ATT size.
            }
        }
        try {
            new BleJpegTransfer(Arrays.copyOf(image, image.length - 1), 185);
            throw new AssertionError("Truncated JPEG accepted");
        } catch (IllegalArgumentException expected) {
            // Missing end marker.
        }
    }
}
