package dev.stash.storage;

import dev.stash.storage.error.CorruptLabelException;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.CharacterCodingException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Properties;

/**
 * The "label" of an object in one disk folder: everything about it except the bytes.
 * Stored as a small properties file named "meta" next to the shard file it points to.
 * All disk folders hold the same label, except {@code shardIndex}.
 *
 * @param size        size of the whole object (not of this shard file)
 * @param etag        MD5 of the whole object, lowercase hex (without the quotes HTTP puts around it)
 * @param dataFile    this folder's shard file, "data-&lt;version id&gt;"; the same name in every folder for one upload
 * @param shardIndex  which shard of every block the data file holds: 0..dataShards-1 data, then parity
 * @param dataShards  erasure settings the object was written with, so it stays readable if the defaults change
 */
public record ObjectMeta(String key, long size, String etag, String contentType, Instant lastModified,
                         String dataFile, int shardIndex, int dataShards, int parityShards, int blockSize) {

    /** The same label for another disk folder. */
    public ObjectMeta withShardIndex(int index) {
        return new ObjectMeta(key, size, etag, contentType, lastModified, dataFile, index, dataShards, parityShards, blockSize);
    }

    /** Whether two labels describe the exact same version of an object (ignoring shardIndex). */
    public boolean sameVersion(ObjectMeta other) {
        return size == other.size
                && dataShards == other.dataShards
                && parityShards == other.parityShards
                && blockSize == other.blockSize
                && key.equals(other.key)
                && etag.equals(other.etag)
                && dataFile.equals(other.dataFile);
    }

    void writeTo(Writer out) throws IOException {
        Properties p = new Properties();
        p.setProperty("key", key);
        p.setProperty("size", Long.toString(size));
        p.setProperty("etag", etag);
        p.setProperty("contentType", contentType);
        p.setProperty("lastModified", lastModified.toString());
        p.setProperty("dataFile", dataFile);
        p.setProperty("shardIndex", Integer.toString(shardIndex));
        p.setProperty("dataShards", Integer.toString(dataShards));
        p.setProperty("parityShards", Integer.toString(parityShards));
        p.setProperty("blockSize", Integer.toString(blockSize));
        p.store(out, null);
    }

    /** @throws CorruptLabelException if a field is missing, unreadable, or out of bounds */
    static ObjectMeta readFrom(Reader in) throws IOException {
        Properties p = new Properties();
        try {
            p.load(in);
            ObjectMeta meta = new ObjectMeta(
                    required(p, "key"),
                    Long.parseLong(required(p, "size")),
                    required(p, "etag"),
                    required(p, "contentType"),
                    Instant.parse(required(p, "lastModified")),
                    required(p, "dataFile"),
                    Integer.parseInt(required(p, "shardIndex")),
                    Integer.parseInt(required(p, "dataShards")),
                    Integer.parseInt(required(p, "parityShards")),
                    Integer.parseInt(required(p, "blockSize")));
            validate(meta);
            return meta;
        } catch (IllegalArgumentException | DateTimeException e) {   // includes NumberFormatException
            throw new CorruptLabelException(e.getMessage());
        } catch (CharacterCodingException e) {
            // Bytes that aren't UTF-8 (bit rot). Other IOExceptions are real disk errors and pass through.
            throw new CorruptLabelException("not valid UTF-8");
        }
    }

    private static void validate(ObjectMeta meta) throws CorruptLabelException {
        if (meta.size < 0) {
            throw new CorruptLabelException("negative size: " + meta.size);
        }
        if (meta.dataShards <= 0) {
            throw new CorruptLabelException("invalid dataShards: " + meta.dataShards);
        }
        if (meta.parityShards < 0) {
            throw new CorruptLabelException("invalid parityShards: " + meta.parityShards);
        }
        if (meta.blockSize <= 0) {
            throw new CorruptLabelException("invalid blockSize: " + meta.blockSize);
        }
        if (meta.shardIndex < 0 || meta.shardIndex >= meta.dataShards + meta.parityShards) {
            throw new CorruptLabelException("invalid shardIndex: " + meta.shardIndex);
        }
        if (!meta.dataFile.startsWith("data-")
                || meta.dataFile.contains("/")
                || meta.dataFile.contains("\\")
                || meta.dataFile.contains("..")) {
            throw new CorruptLabelException("invalid dataFile: " + meta.dataFile);
        }
    }

    private static String required(Properties p, String field) throws CorruptLabelException {
        String value = p.getProperty(field);
        if (value == null) {
            throw new CorruptLabelException("missing field " + field);
        }
        return value;
    }
}
