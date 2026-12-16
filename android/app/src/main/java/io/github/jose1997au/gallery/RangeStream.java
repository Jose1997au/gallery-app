package io.github.jose1997au.gallery;

import java.io.IOException;
import java.io.InputStream;

/**
 * The body of a ranged media response (what lets videos seek).
 *
 * WebView's loader for shouldInterceptRequest applies the request's Range header itself: it reads available() as
 * the file size, works out the bounds, sets Content-Length, then calls skip() up to the first byte. So the stream
 * it gets must start at byte 0 of the file, report the size up to the end of the range, and stop at the end of the
 * range. If a caller ever reads without skipping first, the stream skips to the start of the range on its own.
 */
final class RangeStream extends InputStream {
    final InputStream in;
    final long start, stop;   // the range is [start, stop)
    long pos;
    boolean began;

    RangeStream(InputStream in, long start, long stop) {
        this.in = in;
        this.start = start;
        this.stop = stop;
    }

    /** "bytes=a-b" against a file of the given size: null for the whole file, {-1, -1} when it can't be met. */
    static long[] parse(String range, long size) {
        if (range == null || size <= 0) return null;
        range = range.trim();
        if (!range.regionMatches(true, 0, "bytes=", 0, 6)) return null;
        String spec = range.substring(6).split(",")[0].trim();
        int dash = spec.indexOf('-');
        if (dash < 0) return null;
        long first, last;
        try {
            String a = spec.substring(0, dash).trim(), b = spec.substring(dash + 1).trim();
            if (a.isEmpty()) {   // the last N bytes
                long n = Long.parseLong(b);
                if (n <= 0) return new long[] { -1, -1 };
                first = Math.max(0, size - n);
                last = size - 1;
            } else {
                first = Long.parseLong(a);
                last = b.isEmpty() ? size - 1 : Math.min(Long.parseLong(b), size - 1);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        if (first < 0 || first >= size || first > last) return new long[] { -1, -1 };
        return new long[] { first, last };
    }

    private void begin() throws IOException {
        if (began) return;
        began = true;
        if (pos == 0 && start > 0) skipFully(start);
    }

    private void skipFully(long n) throws IOException {
        while (n > 0) {
            long k = in.skip(n);
            if (k <= 0) {   // some streams only move by reading
                if (in.read() < 0) return;
                k = 1;
            }
            pos += k;
            n -= k;
        }
    }

    @Override
    public long skip(long n) throws IOException {
        if (n <= 0) return 0;
        long k = in.skip(Math.min(n, Math.max(0, stop - pos)));
        if (k > 0) pos += k;
        return Math.max(0, k);
    }

    @Override
    public int read() throws IOException {
        begin();
        if (pos >= stop) return -1;
        int b = in.read();
        if (b >= 0) pos++;
        return b;
    }

    @Override
    public int read(byte[] buf, int off, int len) throws IOException {
        if (len == 0) return 0;
        begin();
        if (pos >= stop) return -1;
        int n = in.read(buf, off, (int) Math.min(len, stop - pos));
        if (n > 0) pos += n;
        return n;
    }

    @Override
    public int available() {
        return (int) Math.min(Math.max(0, stop - pos), Integer.MAX_VALUE);
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
