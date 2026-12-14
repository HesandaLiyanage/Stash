package dev.stash.api.upload;

import java.util.zip.Checksum;

/**
 * CRC-64/NVME, the checksum AWS CLIs and SDKs send by default (x-amz-checksum-crc64nvme). The JDK has
 * CRC32 and CRC32C but not this one.
 * Parameters: polynomial 0xAD93D23594C93659, bits reflected, start and final XOR all ones.
 * Check value ("123456789"): 0xAE8B14860A799888.
 * One table lookup per byte; if uploads ever become CPU-bound here, slicing-by-8 is the next step.
 */
public final class Crc64Nvme implements Checksum {

    private static final long POLY_REFLECTED = Long.reverse(0xAD93D23594C93659L);
    private static final long[] TABLE = new long[256];

    static {
        for (int i = 0; i < 256; i++) {
            long crc = i;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 1) != 0 ? (crc >>> 1) ^ POLY_REFLECTED : crc >>> 1;
            }
            TABLE[i] = crc;
        }
    }

    private long crc = -1L;

    @Override
    public void update(int b) {
        crc = TABLE[(int) ((crc ^ b) & 0xff)] ^ (crc >>> 8);
    }

    @Override
    public void update(byte[] b, int off, int len) {
        long c = crc;
        for (int i = off; i < off + len; i++) {
            c = TABLE[(int) ((c ^ b[i]) & 0xff)] ^ (c >>> 8);
        }
        crc = c;
    }

    @Override
    public long getValue() {
        return ~crc;
    }

    @Override
    public void reset() {
        crc = -1L;
    }
}
