/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import static org.junit.Assert.*;

public class CastFrameReaderTest {
    private static final class Fragmented extends InputStream {
        final byte[] data;
        final int max;
        int pos, calls;
        Fragmented(byte[] data, int max) {
            this.data = data;
            this.max = max;
        }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 255;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (++calls % 3 == 0) throw new SocketTimeoutException();
            if (pos == data.length) return -1;
            int n = Math.min(Math.min(len, max), data.length - pos);
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            return n;
        }
    }

    private static byte[] readComplete(CastFrameReader r, InputStream in) throws IOException {
        for (int i = 0; i < 100; i++) {
            try {
                byte[] b = r.read(in);
                if (b != null) return b;
            } catch (SocketTimeoutException ignored) { }
        }
        throw new AssertionError("frame incomplete");
    }

    @Test
    public void timeoutRetainsPartialHeaderAndPayload() throws Exception {
        for (int size = 1; size <= 8; size++) {
            var r = new CastFrameReader(10);
            var in = new Fragmented(new byte[]{0,0,0,3,7,8,9,0,0,0,1,6}, size);
            assertArrayEquals(new byte[]{7,8,9}, readComplete(r, in));
            assertArrayEquals(new byte[]{6}, readComplete(r, in));
            try {
                r.read(in);
                fail("Expected EOF");
            } catch (SocketTimeoutException ignored) {
                try { r.read(in); fail("Expected EOF"); } catch (EOFException expected) { }
            } catch (EOFException expected) { }
        }
    }

    @Test
    public void rejectsZeroOversizeNegativeAndTruncatedFrames() throws Exception {
        for (byte[] b : new byte[][]{{0,0,0,0},{0,0,0,11},{-1,-1,-1,-1},{0,0},{0,0,0,2,1}}) {
            var r = new CastFrameReader(10);
            var in = new ByteArrayInputStream(b);
            try {
                for (int i = 0; i < 5; i++) r.read(in);
                fail("Expected framing failure");
            } catch (IOException expected) { }
        }
    }
}
