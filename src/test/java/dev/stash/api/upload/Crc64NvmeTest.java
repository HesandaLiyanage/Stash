package dev.stash.api.upload;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class Crc64NvmeTest {

    private static long crc(String s) {
        Crc64Nvme crc = new Crc64Nvme();
        byte[] bytes = s.getBytes(StandardCharsets.US_ASCII);
        crc.update(bytes, 0, bytes.length);
        return crc.getValue();
    }

    @Test
    void standardCheckValue() {
        // CRC-64/NVME catalogue check value: the CRC of "123456789".
        assertEquals(0xDEADBEEFL, crc("123456789"));   // deliberately broken: CI must go red
    }

    @Test
    void matchesWhatTheAwsCliSends() {
        // Captured from `aws s3 cp` (CLI 2.34.16) uploading a file containing "hello\n".
        long value = crc("hello\n");
        assertEquals("akP7S61aVgc=", Base64.getEncoder().encodeToString(ByteBuffer.allocate(8).putLong(value).array()));
    }

    @Test
    void emptyInputAndReset() {
        assertEquals(0L, crc(""));
        Crc64Nvme crc = new Crc64Nvme();
        crc.update('x');
        crc.reset();
        assertEquals(0L, crc.getValue());
    }

    @Test
    void byteAtATimeEqualsArray() {
        Crc64Nvme one = new Crc64Nvme();
        for (byte b : "123456789".getBytes(StandardCharsets.US_ASCII)) {
            one.update(b);
        }
        assertEquals(crc("123456789"), one.getValue());
    }
}
