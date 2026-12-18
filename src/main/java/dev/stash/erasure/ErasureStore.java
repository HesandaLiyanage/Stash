package dev.stash.erasure;

import dev.stash.erasure.error.NotEnoughShardsException;
import dev.stash.storage.LocalStore;
import dev.stash.storage.LocalStore.BucketInfo;
import dev.stash.storage.LocalStore.FolderState;
import dev.stash.storage.LocalStore.OpenData;
import dev.stash.storage.LocalStore.PendingWrite;
import dev.stash.storage.ObjectMeta;
import dev.stash.storage.error.CorruptLabelException;
import dev.stash.storage.error.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32C;

import static dev.stash.storage.error.StorageException.Reason.*;

/**
 * Objects stored as erasure-coded shards over 6 disk folders: {@code dataDir/disk-0 .. disk-5}, one
 * {@link LocalStore} each. Every 1 MiB block of an object becomes 4 data + 2 parity pieces (see
 * {@link ErasureCodec}); disk {@code i} appends piece {@code i} of every block to its shard file. Any 4 disks
 * give the object back.
 *
 * <pre>
 * shard file:  [CRC32C][piece of block 0] [CRC32C][piece of block 1] ...
 * </pre>
 *
 * The CRC is what lets a read tell a rotten piece from a good one: Reed-Solomon can rebuild a missing piece
 * but not spot a wrong one. A piece whose CRC doesn't match is treated as missing.
 *
 * <p>One upload gets one version id, used as the data file name on every disk. A write makes all 6 shard
 * files durable first, then switches the 6 labels. A crash in between leaves some labels on the new version;
 * {@link #recover} rolls it forward, since all of its shards are already on disk.
 */
public final class ErasureStore implements dev.stash.storage.Store {

    private static final Logger LOG = LoggerFactory.getLogger(ErasureStore.class);
    private static final int CRC_BYTES = 4;

    private final ErasureCodec codec = ErasureCodec.STANDARD;
    private final List<LocalStore> disks = new ArrayList<>();

    /**
     * Per key: a write's label switches (and a delete) against a read opening its shards, so a reader never
     * picks up some disks before and some after a switch. Uploads stream outside the lock.
     */
    private final ReentrantLock[] locks = new ReentrantLock[64];

    private final Path dataDir;
    public ErasureStore(Path dataDir) {
        this.dataDir = dataDir;
        for (int i = 0; i < codec.totalShards(); i++) {
            disks.add(new LocalStore(dataDir.resolve("disk-" + i)));
        }
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock(true);
        }
    }

    /** An open object: its label and a stream of its bytes, decoded block by block. The caller must close it. */
    public record StoredObject(ObjectMeta meta, InputStream body) {
    }

    // ---- buckets: a folder on every disk ----

    /** Creates the bucket on every disk. One that exists on only some disks (an interrupted create) is completed. */
    public void createBucket(String bucket) throws IOException {
        int created = 0;
        for (LocalStore disk : disks) {
            if (!disk.hasBucket(bucket)) {
                disk.createBucket(bucket);
                created++;
            }
        }
        if (created == 0) {
            throw new StorageException(BUCKET_EXISTS, "Bucket already exists: " + bucket);
        }
        LOG.info("   created bucket {}/ on {} disks", bucket, created);
    }

    public void deleteBucket(String bucket) throws IOException {
        requireBucket(bucket);
        if (!listObjects(bucket, "").isEmpty()) {
            throw new StorageException(BUCKET_NOT_EMPTY, "The bucket you tried to delete is not empty: " + bucket);
        }
        for (LocalStore disk : disks) {
            if (disk.hasBucket(bucket)) {
                disk.deleteBucket(bucket);   // still refuses if an unreadable remnant is left in it
            }
        }
        LOG.info("   removed bucket {}/ from every disk", bucket);
    }

    /** Buckets found on any disk, sorted by name. */
    public List<BucketInfo> listBuckets() throws IOException {
        Map<String, BucketInfo> found = new TreeMap<>();
        int replies = 0;
        for (LocalStore disk : disks) {
            try {
                for (BucketInfo b : disk.listBuckets()) {
                    found.merge(b.name(), b, (x, y) -> x.created().isBefore(y.created()) ? x : y);
                }
                replies++;
            } catch (IOException e) {
                LOG.warn("bucket scan failed", e);
            }
        }
        if (replies < 4) throw new NotEnoughShardsException("bucket scan unavailable");
        return List.copyOf(found.values());
    }

    public List<ObjectMeta> listObjects(String bucket, String prefix) throws IOException {
        requireBucket(bucket);
        var keys = new TreeSet<String>();
        int replies = 0;
        for (LocalStore disk : disks) {
            if (!disk.hasBucket(bucket)) continue;
            try {
                for (ObjectMeta meta : disk.listObjects(bucket, prefix)) keys.add(meta.key());
                replies++;
            } catch (IOException e) {
                LOG.warn("object scan failed", e);
            }
        }
        if (replies < 4) throw new NotEnoughShardsException("object scan unavailable");
        List<ObjectMeta> objects = new ArrayList<>();
        for (String key : keys) {
            try {
                objects.add(head(bucket, key));
            } catch (StorageException e) {
                if (e.reason() != NO_SUCH_KEY) throw e;
            }
        }
        objects.sort((a, b) -> LocalStore.compareUtf8(a.key(), b.key()));
        LOG.info("   listed  {} objects in {}/ with prefix \"{}\"", objects.size(), bucket, prefix);
        return objects;
    }

    // ---- objects ----

    /**
     * Streams {@code body} through the codec into one shard file per disk, then makes it the current version.
     * Does not close {@code body}. If {@code body} throws (a failed integrity check, a client gone), nothing changes.
     */
    public ObjectMeta put(String bucket, String key, String contentType, InputStream body) throws IOException {
        requireBucket(bucket);
        String dataFile = "data-" + String.format("%013d", System.currentTimeMillis()) + "-" + UUID.randomUUID();
        List<PendingWrite> writes = new ArrayList<>();
        MessageDigest md5 = digest("MD5");
        long size;
        try {
            for (int i = 0; i < disks.size(); i++) {
                if (!disks.get(i).hasBucket(bucket)) {   // a replaced disk; recovery recreates its buckets
                    throw new IOException("disk-" + i + " is missing bucket " + bucket + "; can't write all 6 shards");
                }
                writes.add(disks.get(i).begin(bucket, key, dataFile));
            }
            CRC32C crc = new CRC32C();
            ByteBuffer crcBytes = ByteBuffer.allocate(CRC_BYTES);
            size = codec.encodeStream(new DigestInputStream(body, md5), (block, shards, pieceLength) -> {
                for (int i = 0; i < shards.length; i++) {
                    crc.reset();
                    crc.update(shards[i], 0, pieceLength);
                    OutputStream out = writes.get(i).out();
                    out.write(crcBytes.putInt(0, (int) crc.getValue()).array());
                    out.write(shards[i], 0, pieceLength);
                }
            });
            for (int i = 0; i < writes.size(); i++) {
                disks.get(i).seal(writes.get(i));   // every shard durable before any label moves
            }
        } catch (IOException | RuntimeException e) {
            for (int i = 0; i < writes.size(); i++) {
                disks.get(i).abort(writes.get(i), e);
            }
            throw e;
        }

        String etag = HexFormat.of().formatHex(md5.digest());
        ObjectMeta meta;
        IOException failed = null;
        ReentrantLock lock = lockFor(bucket, key);
        lock.lock();
        try {
            long timestamp = System.currentTimeMillis();
            ObjectMeta[] old = new ObjectMeta[6];
            for (int i = 0; i < 6; i++) {
                old[i] = labelOrNull(i, bucket, key);
                if (old[i] != null) timestamp = Math.max(timestamp,
                        Long.parseLong(old[i].dataFile().substring(5,18)) + 1);
            }
            dataFile = "data-" + timestamp + "-" + UUID.randomUUID();
            meta = new ObjectMeta(key, size, etag, contentType, Instant.now().truncatedTo(ChronoUnit.SECONDS),
                    dataFile, 0, codec.dataShards(), codec.parityShards(), codec.blockSize());
            for (int i = 0; i < 6; i++) disks.get(i).nameSealed(writes.get(i), dataFile);
            for (int i = 0; i < disks.size(); i++) {
                try {
                    disks.get(i).publish(writes.get(i), meta.withShardIndex(i));
                } catch (IOException | RuntimeException e) {
                    if (failed == null) {
                        failed = new IOException("label switch failed on disk " + i + " for " + bucket + "/" + key, e);
                    } else {
                        failed.addSuppressed(e);
                    }
                }
            }
            if (failed == null) {
                for (int i = 0; i < 6; i++) disks.get(i).discardPrevious(writes.get(i), old[i]);
            }
        } finally {
            lock.unlock();
        }
        if (failed != null) {
            throw failed;
        }
        LOG.info("   labels  of {}/{} now point to {} on every disk", bucket, key, show(dataFile));
        return meta;
    }

    /**
     * Opens the object for reading. The first block is decoded before returning, so an object that can't be
     * read at all fails before the reply starts.
     */
    public StoredObject get(String bucket, String key) throws IOException {
        requireBucket(bucket);
        OpenData[] open = new OpenData[disks.size()];
        ObjectMeta meta;
        ReentrantLock lock = lockFor(bucket, key);
        try {
            lock.lock();
            try {
                meta = head(bucket, key);
                for (int i = 0; i < disks.size(); i++) open[i] = openOrNull(i, bucket, key);
            } finally {
                lock.unlock();
            }
            FileChannel[] shards = new FileChannel[codec.totalShards()];
            for (int i = 0; i < open.length; i++) {
                OpenData data = open[i];
                if (data == null) {
                    continue;
                }
                if (data.meta().equals(meta.withShardIndex(i))) {
                    shards[data.meta().shardIndex()] = data.channel();
                } else {
                    data.channel().close();   // another version, or a duplicate index: not needed
                }
            }
            if (count(shards) < 4) throw new NotEnoughShardsException("missing data files");
            LOG.info("   reading {}/{}  ({} bytes) from {} of {} shards", bucket, key, meta.size(), count(shards), shards.length);
            ShardReader reader = new ShardReader(bucket, key, meta, shards);
            reader.prefetchFirstBlock();
            return new StoredObject(meta, reader);
        } catch (IOException | RuntimeException e) {
            for (OpenData data : open) {
                if (data != null) {
                    try {
                        data.channel().close();
                    } catch (IOException suppressed) {
                        e.addSuppressed(suppressed);
                    }
                }
            }
            throw e;
        }
    }

    public ObjectMeta head(String bucket, String key) throws IOException {
        requireBucket(bucket);
        List<ObjectMeta> labels = new ArrayList<>();
        ReentrantLock lock = lockFor(bucket, key);
        lock.lock();
        try {
            for (int i = 0; i < disks.size(); i++) {
                ObjectMeta label = labelOrNull(i, bucket, key);
                if (label != null && label.shardIndex() == i && key.equals(label.key())) {
                    labels.add(label);
                }
            }
        } finally {
            lock.unlock();
        }
        ObjectMeta meta = chooseVersion(bucket, key, labels);
        LOG.info("   labels  of {}/{} read ({} bytes, md5 {})", bucket, key, meta.size(), meta.etag());
        return meta;
    }

    /** Removes the object from every disk. Deleting a key that does not exist is not an error (same as S3). */
    public void delete(String bucket, String key) throws IOException {
        requireBucket(bucket);
        ReentrantLock lock = lockFor(bucket, key);
        lock.lock();
        try {
            for (LocalStore disk : disks) {
                if (disk.hasBucket(bucket)) {
                    disk.delete(bucket, key);
                }
            }
        } finally {
            lock.unlock();
        }
        LOG.info("   removed {}/{} from every disk", bucket, key);
    }

    // ---- crash recovery ----

    /**
     * Runs before the node serves requests. For each object it settles what a crash between disks left:
     * <ul>
     *   <li>a write whose labels switched on some disks only: rolled forward on the others (its shard files are
     *       already durable on every disk: they are made durable before any label switches);</li>
     *   <li>insufficient evidence to recover: keep the remaining shards for when disks return.</li>
     * </ul>
     * Then each disk removes its own leftovers (data files no label points to, temp labels, empty folders).
     */
    public void recover() throws IOException {
        var root = new LocalStore(dataDir);
        if (root.exists()) {
            for (BucketInfo entry : root.listBuckets()) {
                if (!entry.name().matches("disk-[0-5]"))
                    throw new IOException("Legacy storage layout detected. Migrate buckets before starting Stash.");
            }
        }
        for (LocalStore disk : disks) {
            disk.createRoot();
        }
        int rolledForward = 0, unresolved = 0;
        for (String bucket : allBuckets()) {
            for (LocalStore disk : disks) {
                if (!disk.hasBucket(bucket)) {
                    disk.createBucket(bucket);   // a replaced or wiped disk gets the bucket folders back
                }
            }
            Map<String, FolderState[]> objects = new TreeMap<>();
            for (int i = 0; i < disks.size(); i++) {
                for (FolderState state : disks.get(i).scan(bucket)) {
                    objects.computeIfAbsent(state.folder(), f -> new FolderState[disks.size()])[i] = state;
                }
            }
            for (Map.Entry<String, FolderState[]> object : objects.entrySet()) {
                int[] result = settle(bucket, object.getKey(), object.getValue());
                rolledForward += result[0];
                unresolved += result[1];
            }
        }
        if (unresolved > 0) return; // Inconclusive state: retain even unlabelled shards.
        for (LocalStore disk : disks) {
            disk.recover();
        }
        LOG.info("recovery: rolled {} labels forward, {} unresolved objects", rolledForward, unresolved);
    }

    /** @return {labels rolled forward, objects unresolved} */
    private int[] settle(String bucket, String folder, FolderState[] states) throws IOException {
        // The newest version that some label names and that enough disks hold a shard file of.
        var votes = new HashMap<ObjectMeta, Integer>();
        for (int i = 0; i < states.length; i++) {
            if (states[i] == null) continue;
            var label = states[i].label();
            if (label != null && label.shardIndex() == i)
                votes.merge(label.withShardIndex(0), 1, Integer::sum);
        }
        if (votes.isEmpty()) return new int[]{0, 0};
        ObjectMeta newest = null;
        for (ObjectMeta candidate : votes.keySet()) {
            int held = 0;
            for (FolderState state : states) {
                if (state != null && !state.corruptLabel() && state.dataFiles().contains(candidate.dataFile())
                        && (state.label() == null || !state.label().dataFile().equals(candidate.dataFile())
                        || candidate.equals(state.label().withShardIndex(0)))) held++;
            }
            if (held >= 4 && (newest == null || candidate.dataFile().compareTo(newest.dataFile()) > 0
                    || candidate.dataFile().equals(newest.dataFile()) && votes.get(candidate) > votes.get(newest)))
                newest = candidate;
        }
        if (newest == null) return new int[]{0, 1};
        int rolled = 0;
        for (int i = 0; i < states.length; i++) {
            FolderState state = states[i];
            boolean behind = state != null && !state.corruptLabel()
                    && state.dataFiles().contains(newest.dataFile())
                    && (state.label() == null || !state.label().dataFile().equals(newest.dataFile()));
            if (behind) {
                disks.get(i).relabel(bucket, folder, newest.withShardIndex(i));
                rolled++;
            }
        }
        if (rolled > 0) {
            LOG.warn("recovery: rolled {}/{} forward to {} on {} disks", bucket, newest.key(), show(newest.dataFile()), rolled);
        }
        return new int[] {rolled, 0};
    }

    private List<String> allBuckets() throws IOException {
        TreeSet<String> names = new TreeSet<>();
        for (LocalStore disk : disks) {
            for (BucketInfo b : disk.listBuckets()) {
                names.add(b.name());
            }
        }
        return List.copyOf(names);
    }

    // ---- choosing a version ----

    /**
     * The version to serve: the one most disks' labels agree on (newest on a tie), if at least 4 disks hold it.
     *
     * @throws StorageException NO_SUCH_KEY when no disk has a label
     * @throws NotEnoughShardsException when labels exist but no version is on enough disks
     */
    private ObjectMeta chooseVersion(String bucket, String key, Collection<ObjectMeta> labels) throws IOException {
        if (labels.isEmpty()) {
            throw new StorageException(NO_SUCH_KEY, "The specified key does not exist: " + key);
        }
        ObjectMeta chosen = readableVersion(labels);
        if (chosen == null) {
            throw new NotEnoughShardsException(bucket + "/" + key + ": no version is on " + codec.dataShards()
                    + " disks (labels found on " + labels.size() + ")");
        }
        return chosen;
    }

    /** The version most labels agree on, newest on a tie, or null if fewer than 4 agree. */
    private ObjectMeta readableVersion(Collection<ObjectMeta> labels) {
        Map<ObjectMeta, List<ObjectMeta>> byVersion = new LinkedHashMap<>();
        for (ObjectMeta label : labels) {
            byVersion.computeIfAbsent(label.withShardIndex(0), v -> new ArrayList<>()).add(label);
        }
        List<ObjectMeta> best = null;
        for (List<ObjectMeta> group : byVersion.values()) {
            if (best == null || group.size() > best.size()
                    || (group.size() == best.size() && group.getFirst().dataFile().compareTo(best.getFirst().dataFile()) > 0)) {
                best = group;
            }
        }
        return best.size() >= best.getFirst().dataShards() ? best.getFirst() : null;
    }

    private OpenData openOrNull(int disk, String bucket, String key) throws IOException {
        try {
            return disks.get(disk).hasBucket(bucket) ? disks.get(disk).open(bucket, key) : null;
        } catch (CorruptLabelException e) {
            LOG.warn("   disk-{}: unreadable label of {}/{}, using the other disks ({})", disk, bucket, key, e.getMessage());
            return null;
        } catch (IOException e) {
            LOG.warn("   disk-{}: could not open {}/{}, using the other disks ({})", disk, bucket, key, e.toString());
            return null;
        }
    }

    private ObjectMeta labelOrNull(int disk, String bucket, String key) throws IOException {
        try {
            return disks.get(disk).hasBucket(bucket) ? disks.get(disk).label(bucket, key) : null;
        } catch (IOException e) {
            LOG.warn("   disk-{}: unreadable label of {}/{}, using the other disks ({})", disk, bucket, key, e.getMessage());
            return null;
        }
    }

    /** The bucket must exist on at least one disk; disks missing it count as missing shards. */
    private void requireBucket(String bucket) {
        for (LocalStore disk : disks) {
            if (disk.hasBucket(bucket)) {
                return;
            }
        }
        throw new StorageException(NO_SUCH_BUCKET, "The specified bucket does not exist: " + bucket);
    }

    // ---- reading: shard files back into bytes ----

    /**
     * Streams the object block by block. Per block: read the data pieces and check their CRCs; for each one
     * that is missing or bad, read a parity piece instead; then let the codec rebuild and join.
     */
    private final class ShardReader extends InputStream {
        private final String name;
        private final ObjectMeta meta;
        private final FileChannel[] shards;
        private final ErasureCodec objectCodec;
        private final long blocks;
        private final byte[][] pieces;
        private final boolean[] present;
        private final byte[] block;
        private final CRC32C crc = new CRC32C();
        private final ByteBuffer crcBytes = ByteBuffer.allocate(CRC_BYTES);
        private long nextBlock;
        private int blockLength;
        private int position;

        ShardReader(String bucket, String key, ObjectMeta meta, FileChannel[] shards) {
            this.name = bucket + "/" + key;
            this.meta = meta;
            this.shards = shards;
            this.objectCodec = new ErasureCodec(meta.dataShards(), meta.parityShards(), meta.blockSize());
            this.blocks = (meta.size() + meta.blockSize() - 1) / meta.blockSize();
            this.pieces = objectCodec.newShardBuffers();
            this.present = new boolean[shards.length];
            this.block = new byte[meta.blockSize()];
        }

        void prefetchFirstBlock() throws IOException {
            if (blocks > 0) {
                loadNextBlock();
            }
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] out, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (position == blockLength) {
                if (nextBlock == blocks) {
                    return -1;
                }
                loadNextBlock();
            }
            int n = Math.min(len, blockLength - position);
            System.arraycopy(block, position, out, off, n);
            position += n;
            return n;
        }

        private void loadNextBlock() throws IOException {
            long index = nextBlock;
            int length = (int) Math.min(meta.blockSize(), meta.size() - index * meta.blockSize());
            int pieceLength = objectCodec.shardLength(length);
            long offset = index * (CRC_BYTES + (long) objectCodec.shardLength(meta.blockSize()));

            java.util.Arrays.fill(present, false);
            int good = 0;
            for (int i = 0; i < shards.length && good < objectCodec.dataShards(); i++) {   // data first, parity as needed
                if (readPiece(i, index, offset, pieceLength)) {
                    present[i] = true;
                    good++;
                }
            }
            try {
                objectCodec.decode(pieces, present, length, block);
            } catch (NotEnoughShardsException e) {
                throw new NotEnoughShardsException(name + " block " + index + ": " + e.getMessage());
            }
            nextBlock++;
            blockLength = length;
            position = 0;
        }

        /** Reads one piece into {@code pieces[i]}; false if the shard is missing, cut short, unreadable or rotten. */
        private boolean readPiece(int i, long index, long offset, int pieceLength) {
            FileChannel channel = shards[i];
            if (channel == null) {
                return false;
            }
            String problem;
            try {
                crcBytes.clear();
                ByteBuffer piece = ByteBuffer.wrap(pieces[i], 0, pieceLength);
                if (readFully(channel, crcBytes, offset) && readFully(channel, piece, offset + CRC_BYTES)) {
                    crc.reset();
                    crc.update(pieces[i], 0, pieceLength);
                    if ((int) crc.getValue() == crcBytes.getInt(0)) {
                        return true;
                    }
                    problem = "CRC mismatch";
                } else {
                    problem = "shard file too short";
                }
            } catch (IOException e) {
                problem = e.toString();
            }
            LOG.warn("   bad block {} in shard {} of {} ({}): treating it as missing", index, i, name, problem);
            return false;
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (FileChannel channel : shards) {
                if (channel != null) {
                    try {
                        channel.close();
                    } catch (IOException e) {
                        if (failure == null) failure = e; else failure.addSuppressed(e);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    /** @return false if the file ends before the buffer is full */
    private static boolean readFully(FileChannel channel, ByteBuffer buffer, long position) throws IOException {
        while (buffer.hasRemaining()) {
            int n = channel.read(buffer, position);
            if (n < 0) {
                return false;
            }
            position += n;
        }
        return true;
    }

    // ---- helpers ----

    private static int count(Object[] items) {
        int n = 0;
        for (Object item : items) {
            if (item != null) n++;
        }
        return n;
    }

    private ReentrantLock lockFor(String bucket, String key) {
        return locks[Math.floorMod((bucket + "/" + key).hashCode(), locks.length)];
    }

    /** Shortens "data-&lt;13 digits&gt;-&lt;uuid&gt;" for log lines. */
    private static String show(String dataFile) {
        return dataFile.replaceAll("data-(\\d{13}-[0-9a-f]{8})-[0-9a-f-]{27}", "data-$1…");
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is always available in the JDK", e);
        }
    }
}
