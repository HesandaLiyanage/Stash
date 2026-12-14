package dev.stash.api.upload;

import dev.stash.api.error.S3Exception;
import org.eclipse.jetty.http.HttpFields;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UploadRequestTest {

    private static final String SHA256_HELLO = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";

    private static UploadRequest from(String... nameValues) {
        HttpFields.Mutable headers = HttpFields.build();
        for (int i = 0; i < nameValues.length; i += 2) {
            headers.add(nameValues[i], nameValues[i + 1]);
        }
        return UploadRequest.from(headers);
    }

    private static void assertRefused(int status, String code, String... nameValues) {
        S3Exception e = assertThrows(S3Exception.class, () -> from(nameValues));
        assertEquals(status, e.status(), e.getMessage());
        assertEquals(code, e.code(), e.getMessage());
    }

    @Test
    void plainUpload() {
        UploadRequest r = from("Content-Length", "5");
        assertFalse(r.awsChunked());
        assertEquals(5, r.length());
        assertNull(r.md5());
        assertNull(r.payloadSha256());
        assertNull(r.checksum());
    }

    @Test
    void whatTheAwsCliSends() {
        UploadRequest r = from("Content-Length", "5",
                "X-Amz-Content-SHA256", SHA256_HELLO,
                "x-amz-checksum-crc64nvme", "akP7S61aVgc=",
                "x-amz-sdk-checksum-algorithm", "CRC64NVME",
                "Expect", "100-continue");
        assertEquals(32, r.payloadSha256().length);
        assertEquals(ChecksumAlgorithm.CRC64NVME, r.checksum());
        assertEquals(8, r.checksumValue().length);
        assertFalse(r.checksumInTrailer());
    }

    @Test
    void lengthIsRequired() {
        assertRefused(411, "MissingContentLength");
        assertRefused(411, "MissingContentLength", "Content-Encoding", "aws-chunked", "Content-Length", "50");
    }

    @Test
    void awsChunkedUsesTheDecodedLength() {
        UploadRequest r = from("Content-Length", "80",
                "x-amz-content-sha256", "STREAMING-UNSIGNED-PAYLOAD-TRAILER",
                "x-amz-decoded-content-length", "11",
                "x-amz-trailer", "x-amz-checksum-crc32");
        assertTrue(r.awsChunked());
        assertEquals(11, r.length());
        assertNull(r.payloadSha256());
        assertEquals(ChecksumAlgorithm.CRC32, r.checksum());
        assertTrue(r.checksumInTrailer());
        assertNull(r.checksumValue());
    }

    @Test
    void badDecodedLength() {
        assertRefused(400, "InvalidArgument", "Content-Encoding", "aws-chunked", "x-amz-decoded-content-length", "lots");
        assertRefused(400, "InvalidArgument", "Content-Encoding", "aws-chunked", "x-amz-decoded-content-length", "-1");
    }

    @Test
    void fiveGibIsTheLimit() {
        assertEquals(5L << 30, from("Content-Length", "" + (5L << 30)).length());
        assertRefused(400, "EntityTooLarge", "Content-Length", "" + ((5L << 30) + 1));
        assertRefused(400, "EntityTooLarge", "Content-Encoding", "aws-chunked",
                "x-amz-decoded-content-length", "" + ((5L << 30) + 1));
    }

    @Test
    void contentMd5MustBe16BytesOfBase64() {
        assertEquals(16, from("Content-Length", "5", "Content-MD5", "XUFAKrxLKna5cZ2REBfFkg==").md5().length);
        assertRefused(400, "InvalidDigest", "Content-Length", "5", "Content-MD5", "not base64!");
        assertRefused(400, "InvalidDigest", "Content-Length", "5", "Content-MD5", "AAAA");
    }

    @Test
    void contentSha256MustBeKnownValueOrHash() {
        assertNull(from("Content-Length", "5", "x-amz-content-sha256", "UNSIGNED-PAYLOAD").payloadSha256());
        assertRefused(400, "InvalidArgument", "Content-Length", "5", "x-amz-content-sha256", "nonsense");
        assertRefused(400, "InvalidArgument", "Content-Length", "5", "x-amz-content-sha256", SHA256_HELLO.substring(1) + "z");
    }

    @Test
    void checksumHeaderMustHaveTheRightSize() {
        for (ChecksumAlgorithm a : ChecksumAlgorithm.values()) {
            assertEquals(a, from("Content-Length", "5", a.header(), base64Zeros(a.size())).checksum());
            assertRefused(400, "InvalidRequest", "Content-Length", "5", a.header(), base64Zeros(a.size() + 1));
            assertRefused(400, "InvalidRequest", "Content-Length", "5", a.header(), "%%%");
        }
    }

    @Test
    void onlyOneChecksum() {
        assertRefused(400, "InvalidRequest", "Content-Length", "5",
                "x-amz-checksum-crc32", "AAAAAA==", "x-amz-checksum-sha1", base64Zeros(20));
        assertRefused(400, "InvalidRequest", "Content-Encoding", "aws-chunked", "x-amz-decoded-content-length", "5",
                "x-amz-checksum-crc32", "AAAAAA==", "x-amz-trailer", "x-amz-checksum-crc32c");
    }

    @Test
    void trailerMustBeAKnownChecksumOnAnAwsChunkedBody() {
        assertRefused(400, "InvalidRequest", "Content-Length", "5", "x-amz-trailer", "x-amz-checksum-crc32");
        assertRefused(400, "InvalidRequest", "Content-Encoding", "aws-chunked", "x-amz-decoded-content-length", "5",
                "x-amz-trailer", "x-amz-checksum-md4");
    }

    @Test
    void unknownChecksumHeadersAreIgnored() {
        assertNull(from("Content-Length", "5", "x-amz-checksum-type", "FULL_OBJECT").checksum());
    }

    private static String base64Zeros(int n) {
        return java.util.Base64.getEncoder().encodeToString(new byte[n]);
    }
}
