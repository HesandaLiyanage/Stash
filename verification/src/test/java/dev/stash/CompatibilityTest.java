package dev.stash;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.*;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import java.net.URI;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CompatibilityTest {
    static final String B = "sdk-"+UUID.randomUUID();
    static final S3Client s3 = S3Client.builder().region(Region.US_EAST_1)
            .overrideConfiguration(c -> c.addExecutionInterceptor(new software.amazon.awssdk.core.interceptor.ExecutionInterceptor() {
                public void beforeTransmission(software.amazon.awssdk.core.interceptor.Context.BeforeTransmission ctx,
                                               software.amazon.awssdk.core.interceptor.ExecutionAttributes attributes) {
                    var r = ctx.httpRequest();
                    System.out.println(r.method()+" payload="+r.firstMatchingHeader("x-amz-content-sha256").orElse("none"));
                }
            }))
            .credentialsProvider(EnvironmentVariableCredentialsProvider.create())
            .endpointOverride(URI.create("http://localhost:9000")).forcePathStyle(true).build();

    @BeforeAll static void create() {
        s3.createBucket(b->b.bucket(B));
        System.out.println("PASS CreateBucket");
    }

    @AfterAll static void close() {
        try (s3) {
            for (var item : s3.listObjectsV2(b->b.bucket(B)).contents())
                s3.deleteObject(b->b.bucket(B).key(item.key()));
            s3.deleteBucket(b->b.bucket(B));
            System.out.println("PASS DeleteBucket");
        }
    }

    @Test void buckets() {
        assertTrue(s3.listBuckets().buckets().stream().anyMatch(b->B.equals(b.name())));
        s3.headBucket(b->b.bucket(B));
        System.out.println("PASS ListBuckets HeadBucket");
    }

    @ParameterizedTest @ValueSource(ints={0,1,1048576,1048577})
    void roundTrip(int n) {
        String k = n==1 ? "a".repeat(1024) : "résumé/東京 +&%="+n;
        byte[] data = new byte[n];
        new Random(n).nextBytes(data);
        s3.putObject(b->b.bucket(B).key(k).contentType("image/jpeg").metadata(Map.of("origin","sdk")),RequestBody.fromBytes(data));
        var head = s3.headObject(b->b.bucket(B).key(k));
        assertEquals(n,head.contentLength());
        assertEquals("sdk",head.metadata().get("origin"));
        assertEquals("image/jpeg",head.contentType());
        assertArrayEquals(data,s3.getObjectAsBytes(b->b.bucket(B).key(k)).asByteArray());
        assertTrue(s3.listObjectsV2(b->b.bucket(B).prefix(k)).contents().stream().anyMatch(o->k.equals(o.key())));
        if (n==1048577) {
            for (String range : List.of("bytes=1048575-1048576","bytes=-2","bytes=1048575-"))
                assertArrayEquals(Arrays.copyOfRange(data,n-2,n),s3.getObjectAsBytes(b->b.bucket(B).key(k).range(range)).asByteArray());
            assertEquals(416,assertThrows(S3Exception.class,()->s3.getObjectAsBytes(b->b.bucket(B).key(k).range("bytes=1048577-"))).statusCode());
        }
        s3.deleteObject(b->b.bucket(B).key(k));
        assertEquals(404,assertThrows(S3Exception.class,()->s3.getObjectAsBytes(b->b.bucket(B).key(k))).statusCode());
        System.out.println("PASS PutObject GetObject HeadObject ListObjectsV2 DeleteObject bytes="+n);
    }

    @Test void missingBucket() {
        assertEquals(404,assertThrows(S3Exception.class,()->s3.getObjectAsBytes(b->b.bucket(B+"x").key("missing"))).statusCode());
        System.out.println("PASS missing bucket");
    }

    @Test void abort() {
        var id = s3.createMultipartUpload(b->b.bucket(B).key("aborted")).uploadId();
        s3.abortMultipartUpload(b->b.bucket(B).key("aborted").uploadId(id));
        System.out.println("PASS AbortMultipartUpload");
    }

    @Test void multipart() throws Exception {
        var id = s3.createMultipartUpload(b->b.bucket(B).key("large")).uploadId();
        List<CompletedPart> parts = new ArrayList<>();
        byte[] data = new byte[100<<20];
        new Random(117).nextBytes(data);
        var digest = java.security.MessageDigest.getInstance("MD5");
        for (int i=0;i<10;i++) {
            int number = i+1;
            var slice = Arrays.copyOfRange(data,i*(10<<20),number*(10<<20));
            var result = s3.uploadPart(b->b.bucket(B).key("large").uploadId(id).partNumber(number),RequestBody.fromBytes(slice));
            digest.update(java.security.MessageDigest.getInstance("MD5").digest(slice));
            parts.add(CompletedPart.builder().partNumber(number).eTag(result.eTag()).build());
        }
        assertEquals(10,s3.listParts(b->b.bucket(B).key("large").uploadId(id)).parts().size());
        var done = s3.completeMultipartUpload(b->b.bucket(B).key("large").uploadId(id).multipartUpload(m->m.parts(parts)));
        assertEquals("\""+HexFormat.of().formatHex(digest.digest())+"-10\"",done.eTag());
        assertArrayEquals(data,s3.getObjectAsBytes(b->b.bucket(B).key("large")).asByteArray());
        System.out.println("PASS CreateMultipartUpload UploadPart ListParts CompleteMultipartUpload bytes="+data.length);
    }
}
