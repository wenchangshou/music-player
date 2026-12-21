package com.tidalgui.player;

import java.io.IOException;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.ForwardingSource;
import okio.Okio;

/** A bounded, in-memory start of a seekable stream. Never buffer the whole song. */
final class AudioPrefix {
    static final int SIZE = 256 * 1024;
    static final String RANGE = "bytes=0-" + (SIZE - 1);
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)", Pattern.CASE_INSENSITIVE);

    private final byte[] bytes;
    private final long total;
    private final String etag;
    private final String modified;

    private AudioPrefix(byte[] bytes, long total, Response response) {
        this.bytes = bytes;
        this.total = total;
        etag = response.header("ETag");
        modified = response.header("Last-Modified");
    }

    static boolean cacheable(Response response) {
        return !response.cacheControl().noStore() && !response.cacheControl().noCache()
                && response.cacheControl().maxAgeSeconds() != 0
                && "identity".equalsIgnoreCase(response.header("Content-Encoding", "identity"));
    }

    private static long rangeTotal(Response response, long start, long end) {
        Matcher match = CONTENT_RANGE.matcher(response.header("Content-Range", ""));
        if (!match.matches()) return -1;
        try {
            long total = Long.parseLong(match.group(3));
            long length = response.body().contentLength();
            if (Long.parseLong(match.group(1)) == start && Long.parseLong(match.group(2)) == end
                    && total > end && (length == -1 || length == end - start + 1)) return total;
        } catch (NumberFormatException ignored) {
            // Unrepresentable offset. The real playback request will fetch a fresh stream.
        }
        return -1;
    }

    static AudioPrefix prefetch(Response response) throws IOException {
        if (response.code() != 206 || !cacheable(response)) return null;
        long total = rangeTotal(response, 0, SIZE - 1);
        if (total <= SIZE) return null;
        return new AudioPrefix(response.body().source().readByteArray(SIZE), total, response);
    }

    // Mirror only the bytes the player actually consumes. No probe or synchronous
    // read-ahead on a cold play, and no allocation for non-seekable transcodes.
    static Response capture(Response response, Consumer<AudioPrefix> save) {
        ResponseBody body = response.body();
        long total = body.contentLength();
        if (response.code() != 200 || total <= SIZE || !cacheable(response)
                || !"bytes".equalsIgnoreCase(response.header("Accept-Ranges"))) return response;
        ForwardingSource stream = new ForwardingSource(body.source()) {
            private Buffer copy = new Buffer();

            @Override public long read(Buffer sink, long count) throws IOException {
                long n = super.read(sink, count);
                if (copy != null && n > 0) {
                    sink.copyTo(copy, sink.size() - n, Math.min(n, SIZE - copy.size()));
                    if (copy.size() == SIZE) {
                        save.accept(new AudioPrefix(copy.readByteArray(), total, response));
                        copy = null;
                    }
                }
                return n;
            }
        };
        return response.newBuilder().body(ResponseBody.create(Okio.buffer(stream), body.contentType(), total)).build();
    }

    // Media3 must see the length and status of a complete, position-zero GET.
    // A partial or changed tail cannot be joined to a previous representation.
    Response prepend(Response response) {
        if (response.code() != 206 || !cacheable(response)
                || rangeTotal(response, SIZE, total - 1) != total
                || !Objects.equals(etag, response.header("ETag"))
                || !Objects.equals(modified, response.header("Last-Modified"))) return null;
        ResponseBody tail = response.body();
        ForwardingSource stream = new ForwardingSource(tail.source()) {
            int offset;
            @Override public long read(Buffer sink, long count) throws IOException {
                if (offset == bytes.length) return super.read(sink, count);
                int n = (int) Math.min(count, bytes.length - offset);
                sink.write(bytes, offset, n);
                offset += n;
                return n;
            }
        };
        return response.newBuilder().code(200).message("OK")
                .removeHeader("Content-Range").removeHeader("Transfer-Encoding")
                .header("Content-Length", Long.toString(total))
                .body(ResponseBody.create(Okio.buffer(stream), tail.contentType(), total)).build();
    }
}
