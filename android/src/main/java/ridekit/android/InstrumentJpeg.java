// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import android.graphics.Bitmap;
import java.io.ByteArrayOutputStream;
import ridekit.BleJpegTransfer;

/** Encodes a host-rendered instrument image, without acquiring or retaining a screen. */
public final class InstrumentJpeg {
    private InstrumentJpeg() {}

    /** The last quality level may still exceed the 6000 byte target. */
    public static byte[] encode(Bitmap image) {
        if (image == null || image.isRecycled() || image.getWidth() != BleJpegTransfer.WIDTH
                || image.getHeight() != BleJpegTransfer.HEIGHT) {
            throw new IllegalArgumentException("Expected a 345 x 255 bitmap");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(6144);
        for (int quality : new int[]{78, 64, 52, 42, 34}) {
            out.reset();
            if (!image.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                throw new IllegalStateException("JPEG encoding failed");
            }
            if (out.size() <= 6000) break;
        }
        return out.toByteArray();
    }
}
