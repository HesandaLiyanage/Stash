package dev.stash.api.body;

import dev.stash.api.error.ChunkFormatException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Unwraps an "aws-chunked" upload body back into the plain object bytes.
 * Newer AWS CLIs and SDKs send uploads in this format:
 *
 * <pre>
 * 2000;chunk-signature=ab12...\r\n      size in hex, optional extensions after ';'
 * &lt;0x2000 bytes of data&gt;\r\n
 * ...
 * 0;chunk-signature=...\r\n             last chunk has size 0
 * x-amz-checksum-crc32:AAAAAA==\r\n     optional trailer lines
 * \r\n
 * </pre>
 *
 * Signed chunks are checked before the upload can commit. Trailer lines are kept so
 * the upload checks can read a trailer checksum once the body has ended.
 */
public final class AwsChunkedInputStream extends InputStream {

    private static final int MAX_LINE = 4096;
    private static final int MAX_TRAILERS = 16;   // S3 sends one; the cap keeps a hostile body from growing the map

    private final InputStream in;
    private long remaining;       // data bytes left in the current chunk
    private boolean firstChunk = true;
    private boolean done;
    private final Map<String, String> trailers = new HashMap<>();

    public AwsChunkedInputStream(InputStream in) {
        this(in,null);
    }

    private final dev.stash.api.SigV4.Chunks signatures;
    public AwsChunkedInputStream(InputStream in,dev.stash.api.SigV4.Chunks signatures) {
        this.signatures = signatures;
        this.in = in;
    }

    /** True if the request headers say the body is aws-chunked. */
    public static boolean isAwsChunked(String contentEncoding, String contentSha256) {
        return (contentEncoding != null && contentEncoding.contains("aws-chunked"))
                || (contentSha256 != null && contentSha256.startsWith("STREAMING-"));
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) {
            return 0;
        }
        if (remaining == 0 && (done || !nextChunk())) {
            return -1;
        }
        int n = in.read(b, off, (int) Math.min(len, remaining));
        if (n < 0) {
            throw new ChunkFormatException("Body ended inside a chunk");
        }
        remaining -= n;
        if (signatures!=null) {
            signatures.update(b,off,n);
            if (remaining==0) signatures.finish();
        }
        return n;
    }

    /** Reads the next chunk header. Returns false at the final (size 0) chunk. */
    private boolean nextChunk() throws IOException {
        if (!firstChunk && !readLine().isEmpty()) {
            throw new ChunkFormatException("Missing CRLF after chunk data");
        }
        firstChunk = false;

        String header = readLine();
        int semicolon = header.indexOf(';');
        String hex = (semicolon < 0 ? header : header.substring(0, semicolon)).trim();
        long size;
        try {
            size = Long.parseLong(hex, 16);
        } catch (NumberFormatException e) {
            throw new ChunkFormatException("Bad chunk size: " + hex);
        }
        if (size < 0) {
            throw new ChunkFormatException("Bad chunk size: " + hex);
        }
        if (signatures!=null) signatures.begin(header);
        if (size == 0) {
            if (signatures!=null) signatures.finish();
            done = true;
            readTrailers();
            if (signatures!=null) signatures.trailers(trailers);
            return false;
        }
        remaining = size;
        return true;
    }

    /** A trailer value by lower-case name, or null. Only filled in once read() has returned -1. */
    public String trailer(String name) {
        return trailers.get(name);
    }

    /** Trailer lines are "name:value" and end with an empty line (or simply the end of the body). */
    private void readTrailers() throws IOException {
        String line;
        while ((line = readLineOrNull()) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon <= 0 || trailers.size() >= MAX_TRAILERS) {
                throw new ChunkFormatException("Bad trailer line");
            }
            trailers.put(line.substring(0, colon).trim().toLowerCase(Locale.ROOT), line.substring(colon + 1).trim());
        }
    }

    private String readLine() throws IOException {
        String line = readLineOrNull();
        if (line == null) {
            throw new ChunkFormatException("Body ended before the final chunk");
        }
        return line;
    }

    /** One line without its CRLF, or null at end of stream. */
    private String readLineOrNull() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != '\n') {
            if (c < 0) {
                if (line.size() == 0) {
                    return null;
                }
                throw new ChunkFormatException("Body ended inside a chunk header");
            }
            if (line.size() >= MAX_LINE) {
                throw new ChunkFormatException("Chunk header too long");
            }
            line.write(c);
        }
        String s = line.toString(StandardCharsets.US_ASCII);
        return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
    }
}
