package dev.stash.api;

import dev.stash.api.actions.ByteRange;
import dev.stash.api.error.S3Exception;
import org.junit.jupiter.api.Test;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpURI;
import java.time.Instant;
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

    // Public AWS GET Object example. These are fixed vector inputs, never deployment credentials.
    // https://docs.aws.amazon.com/AmazonS3/latest/developerguide/sig-v4-header-based-auth.html
    @Test void awsRangeVector() {
        String access = "AKIAIOSFODNN7EXAMPLE";
        String secret = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
        var time = Instant.parse("2013-05-24T00:00:00Z");
        var uri = HttpURI.from("/test.txt");
        var headers = HttpFields.build()
                .put("Host","examplebucket.s3.amazonaws.com")
                .put("Range","bytes=0-9")
                .put("x-amz-date","20130524T000000Z")
                .put("x-amz-content-sha256","e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
                .put("Authorization","AWS4-HMAC-SHA256 Credential="+access+"/20130524/us-east-1/s3/aws4_request,"
                        +"SignedHeaders=host;range;x-amz-content-sha256;x-amz-date,"
                        +"Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41");
        assertDoesNotThrow(() -> SigV4.verify("GET",uri,headers,access,secret,time));
        assertEquals("InvalidAccessKeyId",assertThrows(S3Exception.class,() ->
                SigV4.verify("GET",uri,headers,"another",secret,time)).code());
        assertEquals("RequestTimeTooSkewed",assertThrows(S3Exception.class,() ->
                SigV4.verify("GET",uri,headers,access,secret,time.plusSeconds(901))).code());
        headers.put("Range","bytes=0-10");
        assertEquals("SignatureDoesNotMatch",assertThrows(S3Exception.class,() ->
                SigV4.verify("GET",uri,headers,access,secret,time)).code());
    }
}
