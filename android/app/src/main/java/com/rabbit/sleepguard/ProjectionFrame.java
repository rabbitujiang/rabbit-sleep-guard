package com.rabbit.sleepguard;

import java.nio.ByteBuffer;

/** Android RGBA_8888 planes may have trailing padding on every row except the last. */
final class ProjectionFrame {
    private ProjectionFrame() {}

    static int dimension(int value, int longest) {
        return Math.max(1, Math.round(value * Math.min(1f, 1600f / longest)));
    }

    static ByteBuffer pixels(ByteBuffer plane, int width, int height, int pixelStride, int rowStride) {
        int row = width * 4;
        if (pixelStride != 4 || width <= 0 || width > 1600 || height <= 0 || height > 1600
                || rowStride < row || (long) rowStride * (height - 1) + row > plane.remaining()) {
            throw new IllegalArgumentException("Invalid RGBA plane");
        }
        ByteBuffer src = plane.slice();
        if (rowStride == row) return src;
        ByteBuffer out = ByteBuffer.allocate(row * height);
        for (int y = 0; y < height; y++) {
            src.limit(y * rowStride + row);
            src.position(y * rowStride);
            out.put(src);
        }
        out.flip();
        return out;
    }
}
