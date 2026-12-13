package com.aaa.daemon;

import com.aaa.daemon.core.Frame;
import java.nio.ByteBuffer;

/** An ImageReader RGBA_8888 plane read in place: no copy of the whole screen. */
final class BufferFrame implements Frame {
    private ByteBuffer buf;
    private int rowStride, pixelStride, w, h;

    void set(ByteBuffer buf, int rowStride, int pixelStride, int w, int h) {
        this.buf = buf;
        this.rowStride = rowStride;
        this.pixelStride = pixelStride;
        this.w = w;
        this.h = h;
    }

    @Override public int width() { return w; }

    @Override public int height() { return h; }

    @Override public int rgb(int x, int y) {
        int o = y * rowStride + x * pixelStride;
        return ((buf.get(o) & 255) << 16) | ((buf.get(o + 1) & 255) << 8) | (buf.get(o + 2) & 255);
    }
}
