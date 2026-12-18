package dev.stash.api.routing;

import dev.stash.api.error.S3Exception;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RouterTest {

    private static Action action(String method, String path, String query) {
        return Router.route(method, path, query).action();
    }

    @Test
    void recognisesTheEightBasicActions() {
        assertEquals(Action.LIST_BUCKETS, action("GET", "/", null));
        assertEquals(Action.CREATE_BUCKET, action("PUT", "/photos", null));
        assertEquals(Action.DELETE_BUCKET, action("DELETE", "/photos", null));
        assertEquals(Action.LIST_OBJECTS, action("GET", "/photos", "list-type=2"));
        assertEquals(Action.PUT_OBJECT, action("PUT", "/photos/cat.jpg", null));
        assertEquals(Action.GET_OBJECT, action("GET", "/photos/cat.jpg", null));
        assertEquals(Action.HEAD_OBJECT, action("HEAD", "/photos/cat.jpg", null));
        assertEquals(Action.DELETE_OBJECT, action("DELETE", "/photos/cat.jpg", null));
    }

    @Test
    void splitsBucketAndKey() {
        S3Request r = Router.route("GET", "/photos/2024/cat.jpg", null);
        assertEquals("photos", r.bucket());
        assertEquals("2024/cat.jpg", r.key());

        S3Request bucketOnly = Router.route("GET", "/photos/", null);
        assertEquals("photos", bucketOnly.bucket());
        assertNull(bucketOnly.key());
    }

    @Test
    void decodesKey() {
        assertEquals("cat pic.jpg", Router.route("GET", "/b/cat%20pic.jpg", null).key());
        assertEquals("café.jpg", Router.route("GET", "/b/caf%C3%A9.jpg", null).key());
        assertEquals("a/b", Router.route("GET", "/b/a%2Fb", null).key());
        assertEquals("a//b", Router.route("GET", "/b/a//b", null).key());
    }

    @Test
    void plusStaysPlus() {
        assertEquals("a+b.jpg", Router.route("GET", "/b/a+b.jpg", null).key());
    }

    @Test
    void parsesQuery() {
        S3Request r = Router.route("GET", "/photos", "list-type=2&prefix=2024%2F&delimiter=%2F&fetch-owner");
        assertEquals(Action.LIST_OBJECTS, r.action());
        assertEquals(Map.of("list-type", "2", "prefix", "2024/", "delimiter", "/", "fetch-owner", ""), r.query());
    }

    @Test
    void sdkOperationIdIsIgnored() {
        assertEquals(Action.PUT_OBJECT, action("PUT", "/photos/cat.jpg", "x-id=PutObject"));
    }

    @Test
    void unknownQueryParamIsUnknown() {
        // Multipart requests must not be mistaken for plain object operations.
        assertEquals(Action.UPLOAD_PART, action("PUT", "/photos/cat.jpg", "partNumber=1&uploadId=x"));
        assertEquals(Action.CREATE_MULTIPART, action("POST", "/photos/cat.jpg", "uploads"));
        assertEquals(Action.UNKNOWN, action("GET", "/photos", "versioning"));
        assertEquals(Action.UNKNOWN, action("POST", "/photos/cat.jpg", null));
    }

    @Test
    void brokenPercentCodeIsRejected() {
        assertThrows(S3Exception.class, () -> Router.route("GET", "/b/a%zz", null));
        assertThrows(S3Exception.class, () -> Router.route("GET", "/b/a%2", null));
        assertThrows(S3Exception.class, () -> Router.route("GET", "/b/a%FF", null));   // not UTF-8
        assertThrows(S3Exception.class, () -> Router.route("GET", "/b", "prefix=%g1"));
    }
}
