package dev.stash.storage;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.CharacterCodingException;
import java.time.DateTimeException;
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

    /** @throws CorruptLabelException if a field is missing or unreadable */
    static ObjectMeta readFrom(Reader in) throws IOException {
        Properties p = new Properties();
        try {
            p.load(in);
            return new ObjectMeta(
                    required(p, "key"),
                    Long.parseLong(required(p, "size")),
                    required(p, "etag"),
                    required(p, "contentType"),
                    Instant.parse(required(p, "lastModified")),
                    required(p, "dataFile"));
        } catch (IllegalArgumentException | DateTimeException e) {   // includes NumberFormatException
            throw new CorruptLabelException(e.getMessage());
        } catch (CharacterCodingException e) {
            // Bytes that aren't UTF-8 (bit rot). Other IOExceptions are real disk errors and pass through.
            throw new CorruptLabelException("not valid UTF-8");
        }
    }

    private static String required(Properties p, String field) throws CorruptLabelException {
        String value = p.getProperty(field);
        if (value == null) {
            throw new CorruptLabelException("missing field " + field);
        }
        return value;
    }

    /** A label that exists but can't be read. Its folder is left alone: nobody knows which data file is current. */
    public static final class CorruptLabelException extends IOException {
        CorruptLabelException(String detail) {
            super("corrupt label: " + detail);
        }
    }
}
