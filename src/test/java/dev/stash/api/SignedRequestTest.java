package dev.stash.api;

import dev.stash.api.actions.ByteRange;
import dev.stash.api.error.S3Exception;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SignedRequestTest {
    @Test void ranges() {
        assertEquals(new ByteRange(3,6),ByteRange.parse("bytes=3-6",10));
        assertEquals(new ByteRange(3,9),ByteRange.parse("bytes=3-",10));
        assertEquals(new ByteRange(7,9),ByteRange.parse("bytes=-3",10));
        assertEquals(416,assertThrows(S3Exception.class,()->ByteRange.parse("bytes=10-",10)).status());
        assertThrows(S3Exception.class,()->ByteRange.parse("bytes=-0",10));
    }
    @Test void canonicalQuery() {
        assertEquals("a=%2B&uploads=&z=3",SigV4.query("z=3&uploads&a=%2B"));
    }
}
