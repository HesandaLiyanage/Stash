package dev.stash.api.upload;

import dev.stash.api.error.S3Exception;
import org.eclipse.jetty.http.HttpStatus;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.function.Function;

/**
 * Passes the body through unchanged while counting it and feeding the fingerprints the headers asked for,
 * all in one pass. At the end of the body it compares; on any mismatch the read that would have returned
 * "end of stream" throws instead.
 *
 * That timing is the whole point: LocalStore copies until end of stream and only then switches the label.
 * A throw before that leaves the old version in place and makes LocalStore delete the new data file.
 */
final class VerifyingInputStream extends FilterInputStream {

    private final UploadRequest expected;
    private final Function<String, String> trailers;
    private final ChecksumAlgorithm.Hasher md5;
    private final ChecksumAlgorithm.Hasher sha256;
    private final ChecksumAlgorithm.Hasher checksum;
    private long count;
    private boolean verified;

    /** @param trailers looks up an aws-chunked trailer by lower-case name once the body has ended */
    VerifyingInputStream(InputStream in, UploadRequest expected, Function<String, String> trailers) {
        super(in);
        this.expected = expected;
        this.trailers = trailers;
        this.md5 = expected.md5() != null ? ChecksumAlgorithm.digest("MD5") : null;
        this.sha256 = expected.payloadSha256() != null ? ChecksumAlgorithm.digest("SHA-256") : null;
        this.checksum = expected.checksum() != null ? expected.checksum().newHasher() : null;
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        int n = in.read(b, off, len);
        if (n < 0) {
            verify();
            return -1;
        }
        count += n;
        if (count > expected.length()) {
            throw incompleteBody();
        }
        if (md5 != null) {
            md5.update(b, off, n);
        }
        if (sha256 != null) {
            sha256.update(b, off, n);
        }
        if (checksum != null) {
            checksum.update(b, off, n);
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        // Skipped bytes would escape the count and the fingerprints.
        throw new IOException("skip is not supported on an upload body");
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    private void verify() {
        if (verified) {
            return;
        }
        verified = true;
        if (count != expected.length()) {
            throw incompleteBody();
        }
        if (md5 != null && !MessageDigest.isEqual(md5.finish(), expected.md5())) {
            throw new S3Exception(HttpStatus.BAD_REQUEST_400, "BadDigest",
                    "The Content-MD5 you specified did not match what we received.");
        }
        if (sha256 != null && !MessageDigest.isEqual(sha256.finish(), expected.payloadSha256())) {
            throw new S3Exception(HttpStatus.BAD_REQUEST_400, "XAmzContentSHA256Mismatch",
                    "The provided 'x-amz-content-sha256' header does not match what was computed.");
        }
        if (checksum != null) {
            ChecksumAlgorithm a = expected.checksum();
            byte[] want = expected.checksumValue();
            if (expected.checksumInTrailer()) {
                String value = trailers.apply(a.header());
                if (value == null) {
                    throw new S3Exception(HttpStatus.BAD_REQUEST_400, "MalformedTrailerError",
                            "The request contained trailing data that was not well-formed: " + a.header() + " is missing.");
                }
                want = UploadRequest.decodeChecksum(a, value);
            }
            if (!MessageDigest.isEqual(checksum.finish(), want)) {
                throw new S3Exception(HttpStatus.BAD_REQUEST_400, "BadDigest",
                        "The " + a.name() + " you specified did not match the calculated checksum.");
            }
        }
    }

    private static S3Exception incompleteBody() {
        return new S3Exception(HttpStatus.BAD_REQUEST_400, "IncompleteBody",
                "You did not provide the number of bytes specified by the Content-Length HTTP header.");
    }
}
