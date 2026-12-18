package dev.stash.api.upload;

import dev.stash.api.body.AwsChunkedInputStream;
import dev.stash.api.error.S3Exception;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;

import java.io.InputStream;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * What an upload's headers promise about its body: the length and the fingerprints to check.
 * {@link #from} checks the headers before a single body byte is read, so a bad request is refused while
 * the client still waits for "100 Continue". {@link #body} then checks the bytes themselves as they stream by.
 *
 * @param awsChunked        the body is wrapped in aws-chunked framing
 * @param length            the object's size: Content-Length, or x-amz-decoded-content-length for aws-chunked
 * @param md5               Content-MD5, or null
 * @param payloadSha256     x-amz-content-sha256 when it is a real hash (not UNSIGNED-PAYLOAD / STREAMING-...), or null
 * @param checksum          the x-amz-checksum-* algorithm, or null
 * @param checksumValue     its expected value, or null if it comes in the aws-chunked trailer
 * @param checksumInTrailer the value comes after the body, as an aws-chunked trailer
 */
public record UploadRequest(boolean awsChunked, long length, byte[] md5, byte[] payloadSha256,
                            ChecksumAlgorithm checksum, byte[] checksumValue, boolean checksumInTrailer) {

    /** S3's limit for one PUT; bigger objects need multipart upload. */
    public static final long MAX_SIZE = 5L << 30;

    private static final Pattern SHA256_HEX = Pattern.compile("[0-9a-fA-F]{64}");

    public static UploadRequest from(HttpFields headers) {
        String contentSha256 = headers.get("x-amz-content-sha256");
        boolean awsChunked = AwsChunkedInputStream.isAwsChunked(headers.get(HttpHeader.CONTENT_ENCODING), contentSha256);
        long length = length(headers, awsChunked);
        if (length > MAX_SIZE) {
            throw new S3Exception(HttpStatus.BAD_REQUEST_400, "EntityTooLarge",
                    "Your proposed upload exceeds the maximum allowed object size.");
        }

        byte[] md5 = contentMd5(headers.get("Content-MD5"));
        byte[] payloadSha256 = payloadSha256(contentSha256);

        // At most one x-amz-checksum-*: either as a header now, or named in x-amz-trailer and sent after the body.
        ChecksumAlgorithm checksum = null;
        byte[] checksumValue = null;
        for (ChecksumAlgorithm a : ChecksumAlgorithm.values()) {
            String value = headers.get(a.header());
            if (value != null) {
                if (checksum != null) {
                    throw multipleChecksums();
                }
                checksum = a;
                checksumValue = decodeChecksum(a, value);
            }
        }
        String trailer = headers.get("x-amz-trailer");
        boolean inTrailer = trailer != null;
        if (inTrailer) {
            if (!awsChunked) {
                throw new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidRequest",
                        "x-amz-trailer is only allowed with aws-chunked bodies.");
            }
            if (checksum != null) {
                throw multipleChecksums();
            }
            checksum = ChecksumAlgorithm.forHeader(trailer.trim());
            if (checksum == null) {
                throw new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidRequest",
                        "The value specified in the x-amz-trailer header is not supported.");
            }
        }
        return new UploadRequest(awsChunked, length, md5, payloadSha256, checksum, checksumValue, inTrailer);
    }

    /** Unwraps aws-chunked if needed, then checks the bytes against what the headers promised. */
    public InputStream body(InputStream raw) {
        return body(raw,null);
    }

    public InputStream body(InputStream raw,org.eclipse.jetty.server.Request request) {
        if (!awsChunked) {
            return new VerifyingInputStream(raw, this, name -> null);
        }
        AwsChunkedInputStream chunked = new AwsChunkedInputStream(raw, request==null ? null :
                (dev.stash.api.SigV4.Chunks)request.getAttribute("stash.chunks"));
        return new VerifyingInputStream(chunked, this, chunked::trailer);
    }

    private static long length(HttpFields headers, boolean awsChunked) {
        if (!awsChunked) {
            // Jetty has already rejected a Content-Length that is not a number.
            long length = headers.getLongField(HttpHeader.CONTENT_LENGTH);
            if (length < 0) {
                throw missingLength();
            }
            return length;
        }
        String decoded = headers.get("x-amz-decoded-content-length");
        if (decoded == null) {
            throw missingLength();
        }
        try {
            long length = Long.parseLong(decoded.trim());
            if (length >= 0) {
                return length;
            }
        } catch (NumberFormatException e) {
            // fall through
        }
        throw new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidArgument",
                "x-amz-decoded-content-length is not a valid length.");
    }

    private static byte[] contentMd5(String value) {
        if (value == null) {
            return null;
        }
        byte[] md5 = decodeBase64(value);
        if (md5 == null || md5.length != 16) {
            throw new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidDigest", "The Content-MD5 you specified is not valid.");
        }
        return md5;
    }

    private static byte[] payloadSha256(String value) {
        if (value == null || value.equals("UNSIGNED-PAYLOAD") || value.startsWith("STREAMING-")) {
            return null;
        }
        if (!SHA256_HEX.matcher(value).matches()) {
            throw new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidArgument",
                    "x-amz-content-sha256 must be UNSIGNED-PAYLOAD, STREAMING-..., or a valid sha256 value.");
        }
        return HexFormat.of().parseHex(value);
    }

    /** Also used for trailer values, which arrive after the body. */
    static byte[] decodeChecksum(ChecksumAlgorithm a, String value) {
        byte[] bytes = decodeBase64(value);
        if (bytes == null || bytes.length != a.size()) {
            throw new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidRequest",
                    "Value for " + a.header() + " header is invalid.");
        }
        return bytes;
    }

    private static byte[] decodeBase64(String value) {
        try {
            return Base64.getDecoder().decode(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static S3Exception missingLength() {
        return new S3Exception(HttpStatus.LENGTH_REQUIRED_411, "MissingContentLength",
                "You must provide the Content-Length HTTP header.");
    }

    private static S3Exception multipleChecksums() {
        return new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidRequest",
                "Expecting a single x-amz-checksum- header. Multiple checksum Types are not allowed.");
    }
}
