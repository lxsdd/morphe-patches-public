/*
 * Copyright 2026 Morphe.
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */
package app.morphe.extension.youtube.cast;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/** Incremental Cast framing: socket timeouts never discard a partially read frame. */
final class CastFrameReader {
    private final int maxBytes;
    private final byte[] header = new byte[4];
    private int headerRead;
    private byte[] payload;
    private int payloadRead;

    CastFrameReader(int maxBytes) {
        if (maxBytes < 1) throw new IllegalArgumentException("Invalid frame limit");
        this.maxBytes = maxBytes;
    }

    /** Returns null for a partial frame. A timeout is propagated without losing progress. */
    byte[] read(InputStream input) throws IOException {
        if (headerRead < header.length) {
            int count = input.read(header, headerRead, header.length - headerRead);
            if (count < 0) throw new EOFException("Cast frame header ended");
            headerRead += count;
            if (headerRead < header.length) return null;
        }
        if (payload == null) {
            int length = ((header[0] & 255) << 24) | ((header[1] & 255) << 16)
                    | ((header[2] & 255) << 8) | (header[3] & 255);
            if (length <= 0 || length > maxBytes) throw new IOException("Invalid Cast frame length");
            payload = new byte[length];
        }
        int count = input.read(payload, payloadRead, payload.length - payloadRead);
        if (count < 0) throw new EOFException("Cast frame payload ended");
        payloadRead += count;
        if (payloadRead < payload.length) return null;
        byte[] complete = payload;
        headerRead = 0;
        payloadRead = 0;
        payload = null;
        return complete;
    }
}
