package dev.stash.api.actions;

import dev.stash.api.error.S3Exception;
import dev.stash.api.routing.S3Request;
import dev.stash.api.xml.Xml;
import dev.stash.erasure.ErasureStore;
import dev.stash.storage.LocalStore.BucketInfo;
import dev.stash.storage.ObjectMeta;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * HTTP side of bucket operations. On success each method completes the callback;
 * on failure it throws and NodeHandler turns the exception into an S3 error.
 */
public final class BucketActions {

    private static final Logger LOG = LoggerFactory.getLogger(BucketActions.class);
    private static final int MAX_KEYS = 1000;   // S3's page size limit

    private final dev.stash.storage.Store store;

    public BucketActions(dev.stash.storage.Store store) {
        this.store = store;
    }

    public void head(S3Request s3, Response response, Callback callback) throws IOException {
        if (store.listBuckets().stream().noneMatch(b -> b.name().equals(s3.bucket())))
            throw new S3Exception(404,"NoSuchBucket","Bucket missing");
        response.setStatus(200);
        callback.succeeded();
    }

    /** PUT /bucket */
    public void create(S3Request s3, Response response, Callback callback) throws IOException {
        store.createBucket(s3.bucket());
        response.setStatus(HttpStatus.OK_200);
        response.getHeaders().put(HttpHeader.LOCATION, "/" + s3.bucket());
        callback.succeeded();
    }

    /** DELETE /bucket */
    public void delete(S3Request s3, Response response, Callback callback) throws IOException {
        store.deleteBucket(s3.bucket());
        response.setStatus(HttpStatus.NO_CONTENT_204);
        callback.succeeded();
    }

    /** GET / : every bucket. */
    public void listBuckets(Response response, Callback callback) throws IOException {
        List<BucketInfo> buckets = store.listBuckets();
        StringBuilder xml = new StringBuilder(Xml.HEADER)
                .append("<ListAllMyBucketsResult xmlns=\"").append(Xml.S3_NAMESPACE).append("\">")
                .append("<Owner><ID>stash</ID><DisplayName>stash</DisplayName></Owner><Buckets>");
        for (BucketInfo bucket : buckets) {
            xml.append("<Bucket>");
            Xml.element(xml, "Name", bucket.name());
            Xml.element(xml, "CreationDate", bucket.created());
            xml.append("</Bucket>");
        }
        xml.append("</Buckets></ListAllMyBucketsResult>");
        sendXml(response, callback, xml.toString());
    }

    /**
     * GET /bucket?list-type=2 : one page of keys (ListObjectsV2).
     * Query: prefix, delimiter, max-keys, continuation-token, start-after, encoding-type=url.
     */
    public void listObjects(S3Request s3, Response response, Callback callback) throws IOException {
        Map<String, String> q = s3.query();
        String prefix = q.getOrDefault("prefix", "");
        String delimiter = q.getOrDefault("delimiter", "");
        String startAfter = q.getOrDefault("start-after", "");
        String token = q.get("continuation-token");
        String encodingType = q.get("encoding-type");

        int maxKeys;
        try {
            maxKeys = Math.min(Integer.parseInt(q.getOrDefault("max-keys", "" + MAX_KEYS)), MAX_KEYS);
        } catch (NumberFormatException e) {
            maxKeys = -1;
        }
        if (maxKeys < 0) {
            throw invalidArgument("Provided max-keys not an integer or within integer range");
        }
        if (encodingType != null && !encodingType.equals("url")) {
            throw invalidArgument("Invalid Encoding Method specified in Request");
        }
        String after;
        try {
            // The token is our own previous nextMarker, base64'd so clients treat it as opaque.
            after = token != null ? decodeToken(token) : startAfter;
        } catch (IllegalArgumentException e) {
            throw invalidArgument("The continuation token provided is incorrect");
        }

        List<ObjectMeta> matching = store.listObjects(s3.bucket(), prefix);
        ListPage page = ListPage.of(matching, prefix, delimiter, after, maxKeys);
        LOG.info("   listed  {} objects, {} folders{}", page.objects().size(), page.commonPrefixes().size(),
                page.truncated() ? ", more on the next page" : "");

        // With encoding-type=url, every key-like value is percent-encoded, so odd characters survive the XML.
        boolean url = encodingType != null;
        StringBuilder xml = new StringBuilder(Xml.HEADER)
                .append("<ListBucketResult xmlns=\"").append(Xml.S3_NAMESPACE).append("\">");
        Xml.element(xml, "Name", s3.bucket());
        Xml.element(xml, "Prefix", encode(prefix, url));
        if (!delimiter.isEmpty()) {
            Xml.element(xml, "Delimiter", encode(delimiter, url));
        }
        Xml.element(xml, "MaxKeys", maxKeys);
        if (url) {
            Xml.element(xml, "EncodingType", "url");
        }
        Xml.element(xml, "KeyCount", page.objects().size() + page.commonPrefixes().size());
        Xml.element(xml, "IsTruncated", page.truncated());
        if (token != null) {
            Xml.element(xml, "ContinuationToken", token);
        }
        if (page.nextMarker() != null) {
            Xml.element(xml, "NextContinuationToken", encodeToken(page.nextMarker()));
        }
        if (!startAfter.isEmpty()) {
            Xml.element(xml, "StartAfter", encode(startAfter, url));
        }
        for (ObjectMeta meta : page.objects()) {
            xml.append("<Contents>");
            Xml.element(xml, "Key", encode(meta.key(), url));
            Xml.element(xml, "LastModified", meta.lastModified());
            Xml.element(xml, "ETag", "\"" + meta.etag() + "\"");
            Xml.element(xml, "Size", meta.size());
            Xml.element(xml, "StorageClass", "STANDARD");
            xml.append("</Contents>");
        }
        for (String commonPrefix : page.commonPrefixes()) {
            xml.append("<CommonPrefixes>");
            Xml.element(xml, "Prefix", encode(commonPrefix, url));
            xml.append("</CommonPrefixes>");
        }
        xml.append("</ListBucketResult>");
        sendXml(response, callback, xml.toString());
    }

    private static void sendXml(Response response, Callback callback, String xml) {
        response.setStatus(HttpStatus.OK_200);
        response.getHeaders().put(HttpHeader.CONTENT_TYPE, "application/xml");
        Content.Sink.write(response, true, xml, callback);
    }

    private static S3Exception invalidArgument(String message) {
        return new S3Exception(HttpStatus.BAD_REQUEST_400, "InvalidArgument", message);
    }

    private static String encodeToken(String marker) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(marker.getBytes(StandardCharsets.UTF_8));
    }

    private static String decodeToken(String token) {
        return new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
    }

    /**
     * Percent-encodes everything except letters, digits, "-_.~" and "/" when {@code url} is set.
     * The AWS CLI decodes "+" as a space, so "+" must be sent as %2B.
     */
    private static String encode(String value, boolean url) {
        if (!url) {
            return value;
        }
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.' || c == '~' || c == '/') {
                out.append(c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xF, 16)))
                        .append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
            }
        }
        return out.toString();
    }
}
