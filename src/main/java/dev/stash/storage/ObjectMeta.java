package dev.stash.storage;

import dev.stash.storage.error.CorruptLabelException;
import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.CharacterCodingException;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Properties;
import java.util.regex.Pattern;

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
                         String dataFile, int shardIndex, int dataShards, int parityShards, int blockSize,
                         boolean tombstone, String nodeOrder, String parts, java.util.Map<String,String> headers) {

    public ObjectMeta(String key, long size, String etag, String contentType, Instant lastModified,
                      String dataFile, int shardIndex, int dataShards, int parityShards, int blockSize) {
        this(key,size,etag,contentType,lastModified,dataFile,shardIndex,dataShards,parityShards,blockSize,
                false,"","",java.util.Map.of());
    }

    /** The same label for another disk folder. */
    public ObjectMeta withShardIndex(int index) {
        return new ObjectMeta(key, size, etag, contentType, lastModified, dataFile, index, dataShards, parityShards, blockSize,
                tombstone, nodeOrder, parts, headers);
    }

    public void writeTo(Writer out) throws IOException {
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
        p.setProperty("tombstone", Boolean.toString(tombstone));
        p.setProperty("nodeOrder", nodeOrder);
        p.setProperty("parts", parts);
        headers.forEach((k,v) -> p.setProperty("header." + k, v));
        p.store(out, null);
    }

    private static final Pattern DATA_FILE = Pattern.compile("data-[0-9]{13}-[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}");

    /** @throws CorruptLabelException if a field is missing or unreadable */
    public static ObjectMeta readFrom(Reader in) throws IOException {
        Properties p = new Properties();
        try {
            p.load(in);
            var headers = new java.util.HashMap<String,String>();
            for (var k : p.stringPropertyNames()) {
                if (k.startsWith("header.x-amz-meta-")) headers.put(k.substring(7), p.getProperty(k));
            }
            String tomb = p.getProperty("tombstone","false");
            if (!"true".equals(tomb) && !"false".equals(tomb))
                throw new CorruptLabelException("invalid tombstone");
            var meta = new ObjectMeta(
                    required(p, "key"),
                    Long.parseLong(required(p, "size")),
                    required(p, "etag"),
                    required(p, "contentType"),
                    Instant.parse(required(p, "lastModified")),
                    required(p, "dataFile"),
                    Integer.parseInt(required(p, "shardIndex")),
                    Integer.parseInt(required(p, "dataShards")),
                    Integer.parseInt(required(p, "parityShards")),
                    Integer.parseInt(required(p, "blockSize")),
                    "true".equals(tomb), p.getProperty("nodeOrder",""),
                    p.getProperty("parts",""), java.util.Map.copyOf(headers));
            if (meta.size < 0 || meta.dataShards != 4 || meta.parityShards != 2
                    || meta.shardIndex < 0 || meta.shardIndex >= 6 || meta.blockSize < 4
                    || meta.blockSize > (16 << 20) || meta.blockSize % 4 != 0
                    || !DATA_FILE.matcher(meta.dataFile).matches()) {
                throw new CorruptLabelException("invalid size, shard settings or version");
            }
            return meta;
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
}
