package dev.stash.api.upload;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import java.util.zip.CRC32C;
import java.util.zip.Checksum;

/** The x-amz-checksum-* algorithms S3 accepts on upload. Values travel as base64 of the big-endian bytes. */
public enum ChecksumAlgorithm {

    CRC32("x-amz-checksum-crc32", 4, () -> crc(new CRC32(), 4)),
    CRC32C("x-amz-checksum-crc32c", 4, () -> crc(new CRC32C(), 4)),
    CRC64NVME("x-amz-checksum-crc64nvme", 8, () -> crc(new Crc64Nvme(), 8)),
    SHA1("x-amz-checksum-sha1", 20, () -> digest("SHA-1")),
    SHA256("x-amz-checksum-sha256", 32, () -> digest("SHA-256"));

    /** Something that eats bytes and gives a fingerprint at the end. */
    public interface Hasher {
        void update(byte[] b, int off, int len);

        byte[] finish();
    }

    private final String header;
    private final int size;
    private final Supplier<Hasher> hasher;

    ChecksumAlgorithm(String header, int size, Supplier<Hasher> hasher) {
        this.header = header;
        this.size = size;
        this.hasher = hasher;
    }

    /** Header name, lower case; the same name is used as the aws-chunked trailer name. */
    public String header() {
        return header;
    }

    /** Size of the value in bytes, after base64 decoding. */
    public int size() {
        return size;
    }

    public Hasher newHasher() {
        return hasher.get();
    }

    static ChecksumAlgorithm forHeader(String name) {
        for (ChecksumAlgorithm a : values()) {
            if (a.header.equalsIgnoreCase(name)) {
                return a;
            }
        }
        return null;
    }

    static Hasher digest(String algorithm) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is required by every JDK", e);
        }
        return new Hasher() {
            public void update(byte[] b, int off, int len) {
                digest.update(b, off, len);
            }

            public byte[] finish() {
                return digest.digest();
            }
        };
    }

    private static Hasher crc(Checksum crc, int size) {
        return new Hasher() {
            public void update(byte[] b, int off, int len) {
                crc.update(b, off, len);
            }

            public byte[] finish() {
                // The CRC sits in the low bytes of the long; keep the last `size` bytes.
                byte[] all = ByteBuffer.allocate(8).putLong(crc.getValue()).array();
                return java.util.Arrays.copyOfRange(all, 8 - size, 8);
            }
        };
    }
}
