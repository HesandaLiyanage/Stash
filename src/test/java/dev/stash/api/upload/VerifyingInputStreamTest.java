package dev.stash.api.upload;

import dev.stash.api.error.S3Exception;
import org.eclipse.jetty.http.HttpFields;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.*;

/** Reads bodies through UploadRequest.body(...), the way ObjectActions.put does. */
class VerifyingInputStreamTest {

    private static final byte[] HELLO = "hello".getBytes(StandardCharsets.US_ASCII);

    private static String read(String body, String... nameValues) throws IOException {
        HttpFields.Mutable headers = HttpFields.build();
        for (int i = 0; i < nameValues.length; i += 2) {
            headers.add(nameValues[i], nameValues[i + 1]);
        }
        InputStream in = UploadRequest.from(headers)
                .body(new ByteArrayInputStream(body.getBytes(StandardCharsets.US_ASCII)));
        return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
    }

    private static void assertRefused(String code, String body, String... nameValues) {
        S3Exception e = assertThrows(S3Exception.class, () -> read(body, nameValues));
        assertEquals(400, e.status(), e.getMessage());
        assertEquals(code, e.code(), e.getMessage());
    }

    private static String b64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static byte[] digest(String algorithm, byte[] data) throws Exception {
        return MessageDigest.getInstance(algorithm).digest(data);
    }

    @Test
    void plainBodyPassesThrough() throws IOException {
        assertEquals("hello", read("hello", "Content-Length", "5"));
    }

    @Test
    void lengthMustMatch() {
        assertRefused("IncompleteBody", "hell", "Content-Length", "5");
        assertRefused("IncompleteBody", "hello!", "Content-Length", "5");
    }

    @Test
    void contentMd5() throws Exception {
        assertEquals("hello", read("hello", "Content-Length", "5", "Content-MD5", b64(digest("MD5", HELLO))));
        assertRefused("BadDigest", "hellO", "Content-Length", "5", "Content-MD5", b64(digest("MD5", HELLO)));
    }

    @Test
    void contentSha256() throws Exception {
        String hex = HexFormat.of().formatHex(digest("SHA-256", HELLO));
        assertEquals("hello", read("hello", "Content-Length", "5", "x-amz-content-sha256", hex));
        assertRefused("XAmzContentSHA256Mismatch", "hellO", "Content-Length", "5", "x-amz-content-sha256", hex);
    }

    @Test
    void everyChecksumAlgorithm() throws Exception {
        for (ChecksumAlgorithm a : ChecksumAlgorithm.values()) {
            String right = b64(expected(a));
            assertEquals("hello", read("hello", "Content-Length", "5", a.header(), right), a.name());
            assertRefused("BadDigest", "hellO", "Content-Length", "5", a.header(), right);
        }
    }

    /** Expected values computed with the JDK (and a fixed value for CRC64NVME, which the JDK lacks). */
    private static byte[] expected(ChecksumAlgorithm a) throws Exception {
        return switch (a) {
            case CRC32 -> {
                CRC32 crc = new CRC32();
                crc.update(HELLO);
                yield java.nio.ByteBuffer.allocate(4).putInt((int) crc.getValue()).array();
            }
            case CRC32C -> {
                java.util.zip.CRC32C crc = new java.util.zip.CRC32C();
                crc.update(HELLO);
                yield java.nio.ByteBuffer.allocate(4).putInt((int) crc.getValue()).array();
            }
            case CRC64NVME -> {
                Crc64Nvme crc = new Crc64Nvme();
                crc.update(HELLO, 0, HELLO.length);
                yield java.nio.ByteBuffer.allocate(8).putLong(crc.getValue()).array();
            }
            case SHA1 -> digest("SHA-1", HELLO);
            case SHA256 -> digest("SHA-256", HELLO);
        };
    }

    @Test
    void awsChunkedWithTrailerChecksum() throws IOException {
        String good = "b\r\nhello world\r\n0\r\nx-amz-checksum-crc32:DUoRhQ==\r\n\r\n";
        String[] headers = {"Content-Encoding", "aws-chunked",
                "x-amz-content-sha256", "STREAMING-UNSIGNED-PAYLOAD-TRAILER",
                "x-amz-decoded-content-length", "11",
                "x-amz-trailer", "x-amz-checksum-crc32"};
        assertEquals("hello world", read(good, headers));
        assertRefused("BadDigest", good.replace("hello", "hellO"), headers);
        assertRefused("MalformedTrailerError", "b\r\nhello world\r\n0\r\n\r\n", headers);
        assertRefused("InvalidRequest", good.replace("DUoRhQ==", "%%%"), headers);
    }

    @Test
    void awsChunkedDecodedLengthMustMatch() {
        assertRefused("IncompleteBody", "b\r\nhello world\r\n0\r\n\r\n",
                "Content-Encoding", "aws-chunked", "x-amz-decoded-content-length", "12");
    }

    @Test
    void verdictComesBeforeEndOfStream() throws IOException {
        // The store copies until read() returns -1; the failure must replace that -1, not come after it.
        HttpFields.Mutable headers = HttpFields.build().add("Content-Length", "5").add("Content-MD5", "AAAAAAAAAAAAAAAAAAAAAA==");
        InputStream in = UploadRequest.from(headers).body(new ByteArrayInputStream(HELLO));
        assertEquals(5, in.read(new byte[10], 0, 10));
        assertThrows(S3Exception.class, () -> in.read(new byte[10], 0, 10));
    }
}
