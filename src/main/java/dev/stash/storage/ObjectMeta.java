package dev.stash.storage;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.time.Instant;
import java.util.Properties;

/**
 * The "label" of an object: everything about it except the bytes.
 * Stored as a small properties file named "meta" next to the data file it points to.
 *
 * @param etag     MD5 of the bytes, lowercase hex (without the quotes HTTP puts around it)
 * @param dataFile name of the file in the object folder that holds the current bytes
 */
public record ObjectMeta(String key, long size, String etag, String contentType,
                         Instant lastModified, String dataFile) {

    void writeTo(Writer out) throws IOException {
        Properties p = new Properties();
        p.setProperty("key", key);
        p.setProperty("size", Long.toString(size));
        p.setProperty("etag", etag);
        p.setProperty("contentType", contentType);
        p.setProperty("lastModified", lastModified.toString());
        p.setProperty("dataFile", dataFile);
        p.store(out, null);
    }

    static ObjectMeta readFrom(Reader in) throws IOException {
        Properties p = new Properties();
        p.load(in);
        return new ObjectMeta(
                p.getProperty("key"),
                Long.parseLong(p.getProperty("size")),
                p.getProperty("etag"),
                p.getProperty("contentType"),
                Instant.parse(p.getProperty("lastModified")),
                p.getProperty("dataFile"));
    }
}
