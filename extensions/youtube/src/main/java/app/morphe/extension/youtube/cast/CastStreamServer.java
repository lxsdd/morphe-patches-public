/*
 * Copyright 2026 Morphe.
 * https://github.com/MorpheApp/morphe-patches/pull/5484
 *
 * See the included NOTICE file for GPLv3 Section 7 terms that apply to this code.
 */

package app.morphe.extension.youtube.cast;

import androidx.annotation.Nullable;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.RejectedExecutionException;

import app.morphe.extension.shared.Logger;

/**
 * Serves media to the Cast device over HTTP, with byte ranges and CORS.
 * <p>
 * Nothing is stored: every range the receiver asks for is fetched from YouTube when it is asked for,
 * so playback starts at once and seeking only fetches what is played.
 * <p>
 * The receiver needs ranges for single files, as it reads the index at the start or the end of the file,
 * and CORS for DASH, as its player fetches the segments with scripts from another origin.
 */
final class CastStreamServer implements Closeable {

    /**
     * Bytes of a resource, written for a range.
     */
    interface Source {
        /** Optional lazy preparation under the downstream request's cancellation scope. */
        default void prepare(RequestContext context) throws IOException { }

        long length();

        String contentType();

        void write(OutputStream output, long start, long count) throws IOException;
    }

    static final String MANIFEST_PATH = "manifest.mpd";
    static final String MP4_PATH = "media.mp4";
    static final String FILE_PATH = "file.mp4";
    private static final String STREAM_PATH_PREFIX = "stream/";
    private static final String CAPTIONS_PATH_PREFIX = "captions/";
    private static final String VTT_CONTENT_TYPE = "text/vtt";
    /**
     * Captions without cues, for captions that could not be fetched.
     */
    private static final byte[] EMPTY_VTT = "WEBVTT\n\n".getBytes(StandardCharsets.UTF_8);
    private static final int MAX_HEADER_LINES = 100;
    private static final int MAX_HEADER_LINE_CHARS = 8192;
    private static final int MAX_HEADER_CHARS = 32768;
    static final int MAX_ACTIVE_REQUESTS = 16;
    private static final int UPSTREAM_TIMEOUT_MILLISECONDS = 20_000;
    private static final int CLIENT_TIMEOUT_MILLISECONDS = 60_000;
    private static final int BACKLOG = 50;
    private static final int BUFFER_SIZE = 64 * 1024;
    /**
     * Largest range asked from YouTube at once, so a receiver that stops reading costs little.
     */
    private static final long UPSTREAM_CHUNK_BYTES = 4L * 1024 * 1024;

    static String streamPath(int itag) {
        return STREAM_PATH_PREFIX + itag;
    }

    static String captionsPath(int index) {
        return CAPTIONS_PATH_PREFIX + index + ".vtt";
    }

    /**
     * Random first path segment, so other devices on the network cannot guess the urls.
     */
    private final String root = "/" + UUID.randomUUID() + "/";
    // Keep confirmed media and at most two uncertain successor preparations.
    private static final int MAX_MEDIA_GENERATIONS = 3;
    private final Map<String, MediaGeneration> generations = new HashMap<>();

    static final class MediaGeneration {
        final String prefix;
        final Map<String, Source> sources = new HashMap<>();
        boolean attempted;
        boolean retired;
        int leases = 1; // Worker preparation lease.
        CastMediaCache cache;

        MediaGeneration(String prefix) { this.prefix = prefix; }
    }

    private record SourceLease(MediaGeneration generation, Source source) { }
    private final ServerSocket serverSocket;
    private final ScheduledThreadPoolExecutor writeDeadlines;
    private final long writeTimeoutMillis;
    private final Object listenerLifecycle = new Object();
    private final Map<Socket, RequestContext> activeRequests = new ConcurrentHashMap<>();
    private final CountDownLatch listenerStopped = new CountDownLatch(1);
    private volatile boolean closed;
    private final InetAddress localAddress;
    private final InetAddress client;

    /**
     * Serves only on the network of the Cast device, and only to it.
     *
     * @param localAddress Address of this device on the network of the Cast device.
     * @param client       Address of the Cast device.
     */
    CastStreamServer(InetAddress localAddress, InetAddress client) throws IOException {
        this(localAddress, client, CLIENT_TIMEOUT_MILLISECONDS);
    }

    /** Package-local shorter deadlines for isolated loopback regression. */
    CastStreamServer(InetAddress localAddress, InetAddress client, long writeTimeoutMillis) throws IOException {
        if (writeTimeoutMillis <= 0) throw new IllegalArgumentException("Invalid write timeout");
        this.localAddress = localAddress;
        this.client = client;
        this.writeTimeoutMillis = writeTimeoutMillis;
        serverSocket = new ServerSocket(0, BACKLOG, localAddress);
        writeDeadlines = new ScheduledThreadPoolExecutor(1, action -> {
            Thread thread = new Thread(action, "Morphe cast write deadline");
            thread.setDaemon(true);
            return thread;
        });
        writeDeadlines.setRemoveOnCancelPolicy(true);
        writeDeadlines.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        Thread thread = new Thread(this::acceptConnections, "Morphe cast server");
        thread.setDaemon(true);
        thread.start();
    }

    MediaGeneration beginMedia(String prefix) throws IOException {
        synchronized (listenerLifecycle) {
            if (closed || generations.size() >= MAX_MEDIA_GENERATIONS
                    || !prefix.matches("video[0-9]+/") || generations.containsKey(prefix)) {
                throw new IOException("Media preparation unavailable");
            }
            MediaGeneration generation = new MediaGeneration(prefix);
            generations.put(prefix, generation);
            return generation;
        }
    }

    void put(MediaGeneration generation, String path, Source source) {
        synchronized (listenerLifecycle) {
            if (!closed && !generation.retired && generations.get(generation.prefix) == generation
                    && path.startsWith(generation.prefix)) generation.sources.put(path, source);
        }
    }

    /** Caller holds the preparation lease, so teardown cannot remove the directory during a write. */
    File cacheFor(MediaGeneration generation, File root) throws IOException {
        synchronized (listenerLifecycle) {
            if (closed || generation.retired || generations.get(generation.prefix) != generation)
                throw new IOException("Media preparation closed");
            if (generation.cache == null) generation.cache = CastMediaCache.create(root);
            return generation.cache.folder();
        }
    }

    boolean markAttempted(MediaGeneration generation) {
        synchronized (listenerLifecycle) {
            if (closed || generation.retired || generations.get(generation.prefix) != generation) return false;
            generation.attempted = true;
            return true;
        }
    }

    /** Only positive receiver playback proof retires previously exposed URLs. */
    void confirmMedia(MediaGeneration generation) {
        List<CastMediaCache> cleanup = new ArrayList<>();
        synchronized (listenerLifecycle) {
            if (closed || !generation.attempted || generations.get(generation.prefix) != generation) return;
            var iterator = generations.values().iterator();
            while (iterator.hasNext()) {
                MediaGeneration old = iterator.next();
                if (old == generation) continue;
                iterator.remove();
                retire(old, cleanup);
            }
        }
        closeCaches(cleanup);
    }

    /** A preparation that never reached LOAD can be removed immediately. */
    void finishPreparation(MediaGeneration generation) {
        List<CastMediaCache> cleanup = new ArrayList<>();
        synchronized (listenerLifecycle) {
            if (!generation.attempted && generations.get(generation.prefix) == generation) {
                generations.remove(generation.prefix);
                retire(generation, cleanup);
            }
            release(generation, cleanup);
        }
        closeCaches(cleanup);
    }

    private static void retire(MediaGeneration generation, List<CastMediaCache> cleanup) {
        generation.retired = true;
        generation.sources.clear();
        collectCache(generation, cleanup);
    }

    private static void release(MediaGeneration generation, List<CastMediaCache> cleanup) {
        generation.leases--;
        collectCache(generation, cleanup);
    }

    private static void collectCache(MediaGeneration generation, List<CastMediaCache> cleanup) {
        if (generation.retired && generation.leases == 0 && generation.cache != null) {
            cleanup.add(generation.cache);
            generation.cache = null;
        }
    }

    private static void closeCaches(List<CastMediaCache> cleanup) {
        for (CastMediaCache cache : cleanup) {
            try { cache.close(); }
            catch (IOException ex) { Logger.printInfo(() -> "Cast media cache cleanup failed"); }
        }
    }

    @Nullable
    private SourceLease acquireSource(String path) {
        synchronized (listenerLifecycle) {
            if (closed) return null;
            int slash = path.indexOf('/');
            if (slash < 0) return null;
            MediaGeneration generation = generations.get(path.substring(0, slash + 1));
            if (generation == null || generation.retired) return null;
            Source source = generation.sources.get(path);
            if (source == null) return null;
            generation.leases++;
            return new SourceLease(generation, source);
        }
    }

    private void releaseSource(SourceLease lease) {
        List<CastMediaCache> cleanup = new ArrayList<>();
        synchronized (listenerLifecycle) {
            release(lease.generation(), cleanup);
        }
        closeCaches(cleanup);
    }

    String getUrl(String path) {
        String host = localAddress.getHostAddress();
        if (localAddress instanceof Inet6Address) {
            host = "[" + host + "]";
        }
        return "http://" + host + ":" + serverSocket.getLocalPort() + root + path;
    }

    boolean isOpen() {
        return !closed && !serverSocket.isClosed();
    }

    /** Explicit completion signal; close itself must not join a worker on the Android main thread. */
    boolean awaitListenerStopped(long timeout, TimeUnit unit) throws InterruptedException {
        return listenerStopped.await(timeout, unit);
    }

    private boolean registerRequest(RequestContext request) {
        synchronized (listenerLifecycle) {
            if (closed || serverSocket.isClosed()
                    || activeRequests.size() >= MAX_ACTIVE_REQUESTS) return false;
            return activeRequests.putIfAbsent(request.socket, request) == null;
        }
    }

    /** Separate request completion from listener termination. */
    boolean awaitRequestsStopped(long timeout, TimeUnit unit) throws InterruptedException {
        long start = System.nanoTime();
        long budget = unit.toNanos(timeout);
        synchronized (listenerLifecycle) {
            while (!activeRequests.isEmpty()) {
                long remaining = budget - (System.nanoTime() - start);
                if (remaining <= 0) return false;
                TimeUnit.NANOSECONDS.timedWait(listenerLifecycle, remaining);
            }
            return true;
        }
    }

    private void unregisterRequest(RequestContext request) {
        synchronized (listenerLifecycle) {
            activeRequests.remove(request.socket, request);
            listenerLifecycle.notifyAll();
        }
    }

    /**
     * The upstream HTTP exchange belongs to exactly one downstream request, including
     * response-header acquisition. Disconnect is best-effort: some HTTP implementations
     * wait for a read lock. Never call it on the service or listener thread.
     */
    static final class RequestContext {
        final Socket socket;
        private boolean cancelled;
        @Nullable private HttpURLConnection upstream;

        RequestContext(Socket socket) { this.socket = socket; }

        synchronized void checkOpen() throws IOException {
            if (cancelled || socket.isClosed()) throw new IOException("Cast request cancelled");
        }

        synchronized void attach(HttpURLConnection connection) throws IOException {
            checkOpen();
            if (upstream != null) throw new IOException("Cast request already has upstream");
            upstream = connection;
        }

        synchronized void detach(HttpURLConnection connection) {
            if (upstream == connection) upstream = null;
        }

        void cancel() {
            HttpURLConnection active;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                active = upstream;
            }
            try { socket.close(); } catch (IOException ignored) { }
            if (active != null) {
                // One cancellation per admitted request. There are at most 16 active
                // requests and no further admissions after terminal server close.
                Thread thread = new Thread(active::disconnect, "Morphe cast upstream cancel");
                thread.setDaemon(true);
                thread.start();
            }
        }
    }

    private void acceptConnections() {
        try {
            while (isOpen()) {
                Socket socket = serverSocket.accept();
                RequestContext request = new RequestContext(socket);
                if (!CastHandoff.sameHost(client, socket.getInetAddress()) || !registerRequest(request)) {
                    // Do not queue excess sockets, block the listener on a reply, or evict active readers.
                    try { socket.close(); } catch (IOException ignored) { }
                    continue;
                }
                try {
                    // SO_TIMEOUT limits reads, not writes; writes have their own deadline.
                    socket.setSoTimeout(CLIENT_TIMEOUT_MILLISECONDS);
                    Thread thread = new Thread(() -> serve(request), "Morphe cast request");
                    thread.setDaemon(true);
                    thread.start();
                } catch (IOException | RuntimeException ex) {
                    unregisterRequest(request);
                    try { socket.close(); } catch (IOException ignored) { }
                    if (isOpen()) Logger.printInfo(() -> "Cast request setup failed");
                }
            }
        } catch (IOException | RuntimeException ex) {
            if (isOpen()) Logger.printException(() -> "Cast server failure", ex);
        } finally {
            // A close may wake a blocked accept asynchronously. Publish termination only after
            // the accept loop has unwound and the listener has really been closed.
            try {
                close();
            } catch (IOException ex) {
                Logger.printException(() -> "Cast server shutdown failure", ex);
            } finally {
                listenerStopped.countDown();
            }
        }
    }

    /** Bound request memory before a complete line has been received. */
    @Nullable
    private static String readHeaderLine(BufferedReader reader) throws IOException {
        StringBuilder line = new StringBuilder();
        for (;;) {
            int value = reader.read();
            if (value == -1) return null;
            if (value == '\n') {
                int length = line.length();
                if (length > 0 && line.charAt(length - 1) == '\r') line.setLength(length - 1);
                return line.toString();
            }
            if (line.length() >= MAX_HEADER_LINE_CHARS) throw new IOException("Cast HTTP header line too long");
            line.append((char) value);
        }
    }

    private void serve(RequestContext context) {
        Socket socket = context.socket;
        SourceLease lease = null;
        try (socket) {
            if (!isOpen()) return;
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String requestLine = readHeaderLine(reader);
            if (requestLine == null) {
                return;
            }
            String range = null;
            int headerChars = requestLine.length();
            boolean complete = false;
            for (int i = 0; i < MAX_HEADER_LINES; i++) {
                String line = readHeaderLine(reader);
                if (line == null) return;
                headerChars += line.length() + 2;
                if (headerChars > MAX_HEADER_CHARS) return;
                if (line.isEmpty()) {
                    complete = true;
                    break;
                }
                if (line.toLowerCase(Locale.US).startsWith("range:")) {
                    range = line.substring(line.indexOf(':') + 1).trim();
                }
            }

            if (!complete || !isOpen()) return;
            String[] request = requestLine.split(" ");
            OutputStream output = new RequestOutput(context);
            if (request.length < 2) {
                return;
            }
            final String method = request[0];
            if (method.equals("OPTIONS")) {
                writeHead(output, "204 No Content", null, 0, null);
                return;
            }
            lease = request[1].startsWith(root)
                    ? acquireSource(request[1].substring(root.length()))
                    : null;
            if (lease == null) {
                writeHead(output, "404 Not Found", null, 0, null);
                return;
            }
            Source source = lease.source();
            final boolean head = method.equals("HEAD");
            if (!head && !method.equals("GET")) {
                writeHead(output, "405 Method Not Allowed", null, 0, null);
                return;
            }

            context.checkOpen();
            source.prepare(context);
            context.checkOpen();
            final long length = source.length();
            @Nullable long[] bounds = parseRange(range, length);
            String finalRange = range;
            Logger.printDebug(() -> "Cast request: " + request[1].substring(root.length()) + " " + finalRange);
            if (bounds == null) {
                writeHead(output, "200 OK", source.contentType(), length, null);
                bounds = new long[]{0, length - 1};
            } else {
                writeHead(output, "206 Partial Content", source.contentType(), bounds[1] - bounds[0] + 1,
                        "bytes " + bounds[0] + "-" + bounds[1] + "/" + length);
            }
            if (!head && length > 0) {
                source.write(output, bounds[0], bounds[1] - bounds[0] + 1);
                output.flush();
            }
        } catch (IOException ex) {
            // The receiver closes connections it no longer needs, such as after seeking.
            Logger.printDebug(() -> "Cast request ended: " + ex.getMessage());
        } finally {
            if (lease != null) releaseSource(lease);
            unregisterRequest(context);
        }
    }

    /**
     * Bound a single blocked write/flush, not the length of a movie or the lifetime of a range.
     * Each completed bounded chunk renews the budget. A timeout revokes only this request.
     * Never hold a monitor across the socket write or close; a late timer cannot revoke
     * an already completed operation, or allow a subsequent write on an expired request.
     */
    private final class RequestOutput extends OutputStream {
        private final RequestContext context;
        private final Socket socket;
        private final OutputStream delegate;
        private final Object deadlineLock = new Object();
        private long sequence;
        private boolean expired;

        RequestOutput(RequestContext context) throws IOException {
            this.context = context;
            this.socket = context.socket;
            delegate = socket.getOutputStream();
        }

        private void expire(long operation) {
            synchronized (deadlineLock) {
                if (expired || sequence != operation) return;
                expired = true;
            }
            context.cancel();
        }

        @FunctionalInterface
        private interface WriteOperation {
            void run() throws IOException;
        }

        private void perform(WriteOperation action) throws IOException {
            final long operation;
            final ScheduledFuture<?> deadline;
            synchronized (deadlineLock) {
                if (expired || closed || socket.isClosed()) throw new IOException("Cast request closed");
                operation = ++sequence;
                try {
                    deadline = writeDeadlines.schedule(() -> expire(operation),
                            writeTimeoutMillis, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException ex) {
                    throw new IOException("Cast request deadline unavailable", ex);
                }
            }
            try {
                action.run();
            } finally {
                synchronized (deadlineLock) {
                    sequence++;
                    deadline.cancel(false);
                }
            }
        }

        @Override public void write(int value) throws IOException {
            perform(() -> delegate.write(value));
        }

        @Override public void write(byte[] buffer, int offset, int count) throws IOException {
            if (offset < 0 || count < 0 || offset > buffer.length - count)
                throw new IndexOutOfBoundsException();
            while (count > 0) {
                final int start = offset;
                final int length = Math.min(BUFFER_SIZE, count);
                perform(() -> delegate.write(buffer, start, length));
                offset += length;
                count -= length;
            }
        }

        @Override public void flush() throws IOException {
            perform(delegate::flush);
        }
    }

    private static void writeHead(OutputStream output, String status, @Nullable String contentType,
                                  long contentLength, @Nullable String contentRange) throws IOException {
        StringBuilder head = new StringBuilder()
                .append("HTTP/1.1 ").append(status).append("\r\n")
                .append("Content-Length: ").append(contentLength).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Access-Control-Allow-Origin: *\r\n")
                .append("Access-Control-Allow-Headers: Range\r\n")
                .append("Access-Control-Expose-Headers: Content-Range, Content-Length\r\n")
                .append("Connection: close\r\n");
        if (contentType != null) {
            head.append("Content-Type: ").append(contentType).append("\r\n");
        }
        if (contentRange != null) {
            head.append("Content-Range: ").append(contentRange).append("\r\n");
        }
        head.append("\r\n");
        output.write(head.toString().getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * @return First and last byte of the range, or null to send the whole resource.
     */
    @Nullable
    static long[] parseRange(@Nullable String header, long length) {
        if (header == null || !header.startsWith("bytes=") || length == 0) {
            return null;
        }
        String spec = header.substring("bytes=".length());
        final int comma = spec.indexOf(',');
        if (comma >= 0) {
            spec = spec.substring(0, comma);
        }
        final int dash = spec.indexOf('-');
        if (dash < 0) {
            return null;
        }
        try {
            String first = spec.substring(0, dash).trim();
            String last = spec.substring(dash + 1).trim();
            if (first.isEmpty()) {
                final long suffix = Long.parseLong(last);
                return new long[]{Math.max(0, length - suffix), length - 1};
            }
            final long start = Long.parseLong(first);
            final long end = last.isEmpty() ? length - 1 : Math.min(Long.parseLong(last), length - 1);
            return start <= end ? new long[]{start, end} : null;
        } catch (NumberFormatException ex) {
            Logger.printInfo(() -> "Invalid range: " + header, ex);
            return null;
        }
    }

    @Override
    public void close() throws IOException {
        RequestContext[] requests;
        List<CastMediaCache> cleanup = new ArrayList<>();
        synchronized (listenerLifecycle) {
            // Only final session teardown calls close. A transport handoff retains this instance.
            closed = true;
            for (MediaGeneration generation : generations.values()) retire(generation, cleanup);
            generations.clear();
            requests = activeRequests.values().toArray(new RequestContext[0]);
        }
        try {
            serverSocket.close();
        } finally {
            // Closing a socket does not write a Cast command. Revoke pending HTTP requests and
            // release readers immediately rather than letting them linger until their timeout.
            for (RequestContext request : requests) request.cancel();
            writeDeadlines.shutdownNow();
            closeCaches(cleanup);
        }
    }

    /**
     * Fixed bytes, such as the manifest.
     */
    static Source bytes(byte[] data, String contentType) {
        return new Source() {
            @Override
            public long length() {
                return data.length;
            }

            @Override
            public String contentType() {
                return contentType;
            }

            @Override
            public void write(OutputStream output, long start, long count) throws IOException {
                output.write(data, (int) start, (int) count);
            }
        };
    }

    static Source file(File file, String contentType) {
        return new Source() {
            @Override
            public long length() {
                return file.length();
            }

            @Override
            public String contentType() {
                return contentType;
            }

            @Override
            public void write(OutputStream output, long start, long count) throws IOException {
                try (RandomAccessFile input = new RandomAccessFile(file, "r")) {
                    input.seek(start);
                    byte[] buffer = new byte[BUFFER_SIZE];
                    long remaining = count;
                    while (remaining > 0) {
                        final int read = input.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                        if (read < 0) {
                            return;
                        }
                        output.write(buffer, 0, read);
                        remaining -= read;
                    }
                }
            }
        };
    }

    /**
     * A YouTube stream, passed through.
     */
    static Source stream(CastStreams.Stream stream, String userAgent) {
        return new Source() {
            @Override
            public long length() {
                return stream.contentLength;
            }

            @Override
            public String contentType() {
                return stream.mimeType;
            }

            @Override
            public void write(OutputStream output, long start, long count) throws IOException {
                copyUpstream(stream.url, userAgent, start, count, output, null);
            }
        };
    }

    /**
     * YouTube captions as WebVTT, which the receiver shows. Fetched once, when first asked for.
     */
    static Source captions(String url, String userAgent) {
        return new Source() {
            // Publish one immutable result only after preparation of an admitted request.
            @Nullable
            private volatile byte[] data;

            @Override
            public synchronized void prepare(RequestContext context) throws IOException {
                context.checkOpen();
                if (data != null) return;
                byte[] fetched = fetchCaptions(url, userAgent, context);
                context.checkOpen();
                data = fetched;
            }

            private byte[] prepared() {
                byte[] snapshot = data;
                if (snapshot == null) throw new IllegalStateException("Captions not prepared");
                return snapshot;
            }

            @Override
            public long length() {
                return prepared().length;
            }

            @Override
            public String contentType() {
                return VTT_CONTENT_TYPE;
            }

            @Override
            public void write(OutputStream output, long start, long count) throws IOException {
                output.write(prepared(), (int) start, (int) count);
            }
        };
    }

    private static byte[] fetchCaptions(String url, String userAgent, RequestContext context) throws IOException {
        HttpURLConnection connection = null;
        try {
            context.checkOpen();
            connection = (HttpURLConnection) new URL(url.replaceAll("&fmt=[^&]*", "") + "&fmt=vtt").openConnection();
            connection.setConnectTimeout(UPSTREAM_TIMEOUT_MILLISECONDS);
            connection.setReadTimeout(UPSTREAM_TIMEOUT_MILLISECONDS);
            connection.setRequestProperty("User-Agent", userAgent);
            context.attach(connection);
            final int code = connection.getResponseCode();
            context.checkOpen();
            if (code != HttpURLConnection.HTTP_OK) {
                Logger.printInfo(() -> "Captions request failed with HTTP " + code);
                return EMPTY_VTT;
            }
            try (InputStream input = connection.getInputStream()) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[BUFFER_SIZE];
                int read;
                while ((read = input.read(buffer)) > 0) {
                    context.checkOpen();
                    data.write(buffer, 0, read);
                }
                context.checkOpen();
                return data.size() > 0 ? data.toByteArray() : EMPTY_VTT;
            }
        } catch (IOException ex) {
            // A cancelled request cannot publish an empty caption result for a later reader.
            context.checkOpen();
            Logger.printInfo(() -> "Captions request failed", ex);
            return EMPTY_VTT;
        } finally {
            if (connection != null) {
                context.detach(connection);
                connection.disconnect();
            }
        }
    }

    interface Patcher {
        /**
         * Changes bytes before they are written.
         *
         * @param position Offset of {@code buffer[0]} in the upstream resource.
         */
        void patch(byte[] buffer, int length, long position);
    }

    /**
     * Copies a range of a YouTube stream, in chunks.
     */
    static void copyUpstream(String url, String userAgent, long start, long count, OutputStream output,
                             @Nullable Patcher patcher) throws IOException {
        if (start < 0 || count < 0 || count > Long.MAX_VALUE - start)
            throw new IOException("Invalid upstream range");
        byte[] buffer = new byte[BUFFER_SIZE];
        long position = start;
        final long end = start + count;
        RequestContext context = output instanceof RequestOutput request ? request.context : null;
        while (position < end) {
            if (context != null) context.checkOpen();
            final long chunkStart = position;
            final long chunkEnd = position + Math.min(end - position, UPSTREAM_CHUNK_BYTES);
            UpstreamResponse response = openUpstream(url, userAgent, position, chunkEnd - 1, context);
            HttpURLConnection connection = response.connection();
            final long responseEnd = response.endInclusive() + 1;
            try (InputStream input = connection.getInputStream()) {
                int read;
                while (position < responseEnd
                        && (read = input.read(buffer, 0, (int) Math.min(buffer.length, responseEnd - position))) > 0) {
                    if (context != null) context.checkOpen();
                    if (patcher != null) {
                        patcher.patch(buffer, read, position);
                    }
                    output.write(buffer, 0, read);
                    position += read;
                }
            } finally {
                if (context != null) context.detach(connection);
                connection.disconnect();
            }
            if (position != responseEnd) throw new IOException("Truncated upstream byte range");
            if (position == chunkStart) throw new IOException("Upstream stream made no progress");
        }
    }

    static byte[] readUpstream(String url, String userAgent, long start, long end) throws IOException {
        if (start < 0 || end < start || end == Long.MAX_VALUE || end - start >= Integer.MAX_VALUE)
            throw new IOException("Invalid upstream read range");
        UpstreamResponse response = openUpstream(url, userAgent, start, end, null);
        HttpURLConnection connection = response.connection();
        try (InputStream input = connection.getInputStream()) {
            if (response.endInclusive() != end) throw new IOException("Short upstream read range");
            byte[] data = new byte[(int) (end - start + 1)];
            int offset = 0;
            int read;
            while (offset < data.length && (read = input.read(data, offset, data.length - offset)) > 0) {
                offset += read;
            }
            if (offset != data.length) {
                throw new IOException("Short read from stream: " + offset + " of " + data.length);
            }
            return data;
        } finally {
            connection.disconnect();
        }
    }

    private record UpstreamResponse(HttpURLConnection connection, long endInclusive) { }

    private static final java.util.regex.Pattern CONTENT_RANGE = java.util.regex.Pattern.compile(
            "bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Validate byte provenance before any media bytes can be forwarded or patched.
     * A valid shorter 206 is usable by the streaming loop, which resumes exactly after it.
     * A 200 is only usable from byte zero; it may contain a larger complete representation.
     */
    static long upstreamResponseEnd(int code, @Nullable String contentRange, long contentLength,
                                    @Nullable String encoding, long start, long end) throws IOException {
        if (start < 0 || end < start || end == Long.MAX_VALUE)
            throw new IOException("Invalid requested byte range");
        if (encoding != null && !encoding.trim().equalsIgnoreCase("identity"))
            throw new IOException("Encoded upstream byte range");
        if (code == HttpURLConnection.HTTP_OK && start == 0 && contentRange == null) {
            if (contentLength >= 0 && contentLength <= end) throw new IOException("Short upstream representation");
            return end;
        }
        if (code != HttpURLConnection.HTTP_PARTIAL || contentRange == null)
            throw new IOException("Missing upstream partial response");
        var match = CONTENT_RANGE.matcher(contentRange.trim());
        if (!match.matches()) throw new IOException("Invalid upstream content range");
        try {
            long first = Long.parseLong(match.group(1));
            long last = Long.parseLong(match.group(2));
            if (first != start || last < first || last > end
                    || (!match.group(3).equals("*") && Long.parseLong(match.group(3)) <= last)
                    || (contentLength >= 0 && contentLength != last - first + 1))
                throw new IOException("Mismatched upstream content range");
            return last;
        } catch (NumberFormatException ex) {
            throw new IOException("Invalid upstream range number", ex);
        }
    }

    private static UpstreamResponse openUpstream(String url, String userAgent, long start, long end,
                                                  @Nullable RequestContext context) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        boolean opened = false;
        try {
            connection.setConnectTimeout(UPSTREAM_TIMEOUT_MILLISECONDS);
            connection.setReadTimeout(UPSTREAM_TIMEOUT_MILLISECONDS);
            connection.setRequestProperty("User-Agent", userAgent);
            connection.setRequestProperty("Range", "bytes=" + start + "-" + end);
            connection.setRequestProperty("Accept-Encoding", "identity");
            if (context != null) context.attach(connection);
            final int code = connection.getResponseCode();
            if (context != null) context.checkOpen();
            long responseEnd = upstreamResponseEnd(code, connection.getHeaderField("Content-Range"),
                    connection.getContentLengthLong(), connection.getHeaderField("Content-Encoding"), start, end);
            opened = true;
            return new UpstreamResponse(connection, responseEnd);
        } finally {
            if (!opened) {
                if (context != null) context.detach(connection);
                connection.disconnect();
            }
        }
    }
}
