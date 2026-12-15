package dev.stash.api.body;

import dev.stash.api.error.ChunkFormatException;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class AwsChunkedInputStreamTest {

    private static String decode(String body) throws IOException {
        var in = new AwsChunkedInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.US_ASCII)));
        return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    }

    @Test
    void signedChunks() throws IOException {
        String body = "5;chunk-signature=aaaa\r\nhello\r\n"
                + "6;chunk-signature=bbbb\r\n world\r\n"
                + "0;chunk-signature=cccc\r\n\r\n";
        assertEquals("hello world", decode(body));
    }

    @Test
    void unsignedWithTrailer() throws IOException {
        // What AWS CLI v2 sends by default: no signatures, a CRC checksum after the last chunk.
        String body = "b\r\nhello world\r\n0\r\nx-amz-checksum-crc32:DUoRhQ==\r\n\r\n";
        assertEquals("hello world", decode(body));
    }

    @Test
    void emptyObject() throws IOException {
        assertEquals("", decode("0\r\n\r\n"));
    }

    @Test
    void chunkDataMayContainCrlf() throws IOException {
        assertEquals("a\r\nb", decode("4\r\na\r\nb\r\n0\r\n\r\n"));
    }

    @Test
    void detectsFormatFromHeaders() {
        assertTrue(AwsChunkedInputStream.isAwsChunked("aws-chunked", null));
        assertTrue(AwsChunkedInputStream.isAwsChunked("aws-chunked,gzip", null));
        assertTrue(AwsChunkedInputStream.isAwsChunked(null, "STREAMING-UNSIGNED-PAYLOAD-TRAILER"));
        assertFalse(AwsChunkedInputStream.isAwsChunked(null, "UNSIGNED-PAYLOAD"));
        assertFalse(AwsChunkedInputStream.isAwsChunked(null, null));
    }

    @Test
    void rejectsBrokenFraming() {
        for (String body : new String[]{
                "zz\r\nhello\r\n0\r\n\r\n",     // size is not hex
                "5\r\nhel",                     // ends inside a chunk
                "5\r\nhelloXX0\r\n\r\n",        // no CRLF after the data
                "5\r\nhello\r\n",               // no final chunk
        }) {
            assertThrows(ChunkFormatException.class, () -> decode(body), body);
        }
    }
}
