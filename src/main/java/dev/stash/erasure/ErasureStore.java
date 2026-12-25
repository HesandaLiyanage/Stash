package dev.stash.erasure;

import dev.stash.erasure.error.NotEnoughShardsException;
import dev.stash.storage.BucketName;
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
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
public final class ErasureStore {

    private static final Logger LOG = LoggerFactory.getLogger(ErasureStore.class);
    private static final int CRC_BYTES = 4;

    private final Path dataDir;
    private final ErasureCodec codec = ErasureCodec.STANDARD;
    private final List<LocalStore> disks = new ArrayList<>();

    /**
     * Per key: a write's label switches (and a delete) against a read opening its shards, so a reader never
     * picks up some disks before and some after a switch. Uploads stream outside the lock.
     */
    private final ReentrantLock[] locks = new ReentrantLock[64];

    public ErasureStore(Path dataDir) {
        this.dataDir = dataDir;
        for (int i = 0; i < codec.totalShards(); i++) {
            disks.add(new LocalStore(dataDir.resolve("disk-" + i)));
        }
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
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

    /** Buckets found on any readable disk, sorted by name. */
    public List<BucketInfo> listBuckets() throws IOException {
        Map<String, BucketInfo> found = new TreeMap<>();
        for (int i = 0; i < disks.size(); i++) {
            LocalStore disk = disks.get(i);
            if (!disk.exists()) {
                continue;
            }
            try {
                for (BucketInfo b : disk.listBuckets()) {
                    found.merge(b.name(), b, (x, y) -> x.created().isBefore(y.created()) ? x : y);
                }
            } catch (IOException e) {
                LOG.warn("   disk-{}: could not list buckets, using the other disks ({})", i, e.toString());
            }
        }
        LOG.info("   found   {} buckets", found.size());
        return List.copyOf(found.values());
    }

    /** Objects whose key starts with {@code prefix}: a key is listed when enough disks hold one version of it. */
    public List<ObjectMeta> listObjects(String bucket, String prefix) throws IOException {
        requireBucket(bucket);
        Map<String, List<ObjectMeta>> byKey = new HashMap<>();
        for (int i = 0; i < disks.size(); i++) {
            LocalStore disk = disks.get(i);
            if (!disk.hasBucket(bucket)) {
                continue;
            }
            try {
                for (ObjectMeta meta : disk.listObjects(bucket, prefix)) {
                    if (meta.shardIndex() == i) {
                        byKey.computeIfAbsent(meta.key(), k -> new ArrayList<>()).add(meta);
                    } else {
                        LOG.warn("   disk-{}: ignoring label of {}/{} with wrong shardIndex {}", i, bucket, meta.key(), meta.shardIndex());
                    }
                }
            } catch (IOException e) {
                LOG.warn("   disk-{}: could not list {}/, using the other disks ({})", i, bucket, e.toString());
            }
        }
        List<ObjectMeta> objects = new ArrayList<>();
        for (Map.Entry<String, List<ObjectMeta>> entry : byKey.entrySet()) {
            ObjectMeta chosen = readableVersion(entry.getValue());
            if (chosen == null) {
                // Re-read under the per-key lock in case a concurrent overwrite split the unlocked scan.
                chosen = readableVersion(readLabelsLocked(bucket, entry.getKey(), new int[1]));
            }
            if (chosen != null) {
                objects.add(chosen);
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
        ObjectMeta meta = new ObjectMeta(key, size, etag, contentType, Instant.now().truncatedTo(ChronoUnit.SECONDS),
                dataFile, 0, codec.dataShards(), codec.parityShards(), codec.blockSize());
        LOG.info("   wrote   {} shard files of {}/{}  ({} bytes, md5 {})", writes.size(), bucket, key, size, etag);

        // Switch every disk, even after one fails: the more disks hold the new version, the safer it is.
        // Keep old shard files until enough disks have switched so a partial failure never destroys both versions.
        IOException failed = null;
        String[] oldFiles = new String[disks.size()];
        int committed = 0;
        ReentrantLock lock = lockFor(bucket, key);
        lock.lock();
        try {
            for (int i = 0; i < disks.size(); i++) {
                try {
                    oldFiles[i] = disks.get(i).commitKeepOld(writes.get(i), meta.withShardIndex(i));
                    committed++;
                } catch (IOException | RuntimeException e) {
                    if (failed == null) {
                        failed = new IOException("label switch failed on disk " + i + " for " + bucket + "/" + key, e);
                    } else {
                        failed.addSuppressed(e);
                    }
                }
            }
        } finally {
            lock.unlock();
        }
        if (committed >= codec.dataShards()) {
            for (int i = 0; i < disks.size(); i++) {
                if (oldFiles[i] != null) {
                    disks.get(i).removeOldData(bucket, key, oldFiles[i]);
                }
            }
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
        int[] problems = {0};
        ObjectMeta meta;
        ReentrantLock lock = lockFor(bucket, key);
        lock.lock();
        try {
            for (int i = 0; i < disks.size(); i++) {
                open[i] = openOrNull(i, bucket, key, problems);
            }
        } finally {
            lock.unlock();
        }
        try {
            meta = chooseVersion(bucket, key, labelsOf(open), problems[0]);
            FileChannel[] shards = new FileChannel[meta.dataShards() + meta.parityShards()];
            for (OpenData data : open) {
                if (data == null) {
                    continue;
                }
                if (data.meta().sameVersion(meta) && shards[data.meta().shardIndex()] == null) {
                    shards[data.meta().shardIndex()] = data.channel();
                } else {
                    data.channel().close();   // another version, or a duplicate index: not needed
                }
            }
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
        int[] problems = {0};
        List<ObjectMeta> labels = readLabelsLocked(bucket, key, problems);
        ObjectMeta meta = chooseVersion(bucket, key, labels, problems[0]);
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
     * Runs before the node serves requests. Rejects pre-erasure single-disk layouts, then settles what a crash
     * between disks left: a write whose labels switched on some disks only is rolled forward on the others if
     * enough usable disks hold its shard file. Surviving shards of an under-replicated object are never deleted
     * here (missing disks are unknown, not proof of a delete).
     * Then each disk removes its own leftovers (data files no label points to, temp labels, empty folders).
     */
    public void recover() throws IOException {
        rejectLegacyLayout();
        for (LocalStore disk : disks) {
            disk.createRoot();
        }
        int rolledForward = 0;
        Set<String> unresolved = new HashSet<>();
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
                int rolled = settle(bucket, object.getKey(), object.getValue(), unresolved);
                rolledForward += rolled;
            }
        }
        for (LocalStore disk : disks) {
            disk.recover(unresolved);
        }
        LOG.info("recovery: rolled {} labels forward, kept {} unresolved objects untouched", rolledForward, unresolved.size());
    }

    /** Fails startup if {@code dataDir} contains pre-erasure bucket folders directly instead of {@code disk-0..5}. */
    private void rejectLegacyLayout() throws IOException {
        if (!Files.isDirectory(dataDir)) {
            return;
        }
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(dataDir, Files::isDirectory)) {
            for (Path dir : dirs) {
                String name = dir.getFileName().toString();
                if (!isDiskFolderName(name) && BucketName.isValid(name)) {
                    throw new IOException("Found pre-erasure bucket folder '" + name + "' directly under " + dataDir
                            + "; expected disk-0..disk-" + (disks.size() - 1));
                }
                if (isDiskFolderName(name) && containsLegacyObjectFolder(dir)) {
                    throw new IOException("Found pre-erasure bucket folder '" + name + "' holding object hash folders under "
                            + dataDir + "; expected bucket folders inside disk-0..disk-" + (disks.size() - 1));
                }
            }
        }
    }

    private boolean isDiskFolderName(String name) {
        for (int i = 0; i < disks.size(); i++) {
            if (name.equals("disk-" + i)) {
                return true;
            }
        }
        return false;
    }

    /** A 64-character lowercase hex child folder is a SHA-256 object folder, never a valid bucket name (max 63 chars). */
    private static boolean containsLegacyObjectFolder(Path diskDir) throws IOException {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(diskDir, Files::isDirectory)) {
            for (Path child : children) {
                if (isSha256Hex(child.getFileName().toString())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isSha256Hex(String name) {
        if (name.length() != 64) {
            return false;
        }
        for (int i = 0; i < 64; i++) {
            char c = name.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    /** @return number of labels rolled forward */
    private int settle(String bucket, String folder, FolderState[] states, Set<String> unresolved) throws IOException {
        ObjectMeta target = chooseRecoveryVersion(states);
        if (target == null) {
            if (hasAnyLabel(states)) {
                unresolved.add(bucket + "/" + folder);
                LOG.warn("recovery: kept {}/{} untouched: fewer than {} usable disks hold any committed version",
                        bucket, folder, codec.dataShards());
            }
            return 0;
        }
        int rolled = 0;
        for (int i = 0; i < states.length; i++) {
            FolderState state = states[i];
            boolean behind = state != null && !state.corruptLabel()
                    && state.dataFiles().contains(target.dataFile())
                    && (state.label() == null || !state.label().sameVersion(target));
            if (behind) {
                disks.get(i).relabel(bucket, folder, target.withShardIndex(i));
                rolled++;
            }
        }
        if (rolled > 0) {
            LOG.warn("recovery: rolled {}/{} forward to {} on {} disks", bucket, target.key(), show(target.dataFile()), rolled);
        }
        return rolled;
    }

    /**
     * Picks the version to roll forward: prefers the version with the most committed matching labels
     * (tie-breaking by newest dataFile) among versions held by enough usable (non-corrupt) disks.
     */
    private ObjectMeta chooseRecoveryVersion(FolderState[] states) {
        Map<VersionKey, List<ObjectMeta>> committed = new LinkedHashMap<>();
        for (int i = 0; i < states.length; i++) {
            FolderState state = states[i];
            if (state != null && !state.corruptLabel() && state.label() != null && state.label().shardIndex() == i) {
                committed.computeIfAbsent(VersionKey.of(state.label()), k -> new ArrayList<>()).add(state.label());
            }
        }
        ObjectMeta best = null;
        int bestCommits = 0;
        for (List<ObjectMeta> group : committed.values()) {
            ObjectMeta candidate = group.getFirst();
            int usable = countUsableShards(states, candidate.dataFile());
            if (usable < candidate.dataShards()) {
                continue;
            }
            int commits = group.size();
            if (best == null || commits > bestCommits
                    || (commits == bestCommits && candidate.dataFile().compareTo(best.dataFile()) > 0)) {
                best = candidate;
                bestCommits = commits;
            }
        }
        return best;
    }

    private static int countUsableShards(FolderState[] states, String dataFile) {
        int usable = 0;
        for (FolderState state : states) {
            if (state != null && !state.corruptLabel() && state.dataFiles().contains(dataFile)) {
                usable++;
            }
        }
        return usable;
    }

    private static boolean hasAnyLabel(FolderState[] states) {
        for (FolderState state : states) {
            if (state != null && (state.label() != null || state.corruptLabel())) {
                return true;
            }
        }
        return false;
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

    /** Version-wide identity: all disks holding the same version must agree on these fields. */
    private record VersionKey(String key, long size, String etag, String dataFile,
                              int dataShards, int parityShards, int blockSize) {
        static VersionKey of(ObjectMeta m) {
            return new VersionKey(m.key(), m.size(), m.etag(), m.dataFile(), m.dataShards(), m.parityShards(), m.blockSize());
        }
    }

    /**
     * The version to serve: the one most disks' labels agree on (newest on a tie), if at least 4 disks hold it.
     *
     * @throws StorageException NO_SUCH_KEY when no disk has a label and no disk reported a read/corrupt error
     * @throws NotEnoughShardsException when labels or disk errors exist but no version is on enough disks
     */
    private ObjectMeta chooseVersion(String bucket, String key, Collection<ObjectMeta> labels, int problems) throws IOException {
        if (labels.isEmpty() && problems == 0) {
            throw new StorageException(NO_SUCH_KEY, "The specified key does not exist: " + key);
        }
        ObjectMeta chosen = readableVersion(labels);
        if (chosen == null) {
            throw new NotEnoughShardsException(bucket + "/" + key + ": no version is on " + codec.dataShards()
                    + " disks (valid labels: " + labels.size() + ", disk errors: " + problems + ")");
        }
        return chosen;
    }

    /** The version most labels agree on (all version-wide fields), newest on a tie, or null if fewer than dataShards agree. */
    private ObjectMeta readableVersion(Collection<ObjectMeta> labels) {
        if (labels.isEmpty()) {
            return null;
        }
        Map<VersionKey, List<ObjectMeta>> byVersion = new LinkedHashMap<>();
        for (ObjectMeta label : labels) {
            byVersion.computeIfAbsent(VersionKey.of(label), v -> new ArrayList<>()).add(label);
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

    private List<ObjectMeta> readLabelsLocked(String bucket, String key, int[] problems) {
        List<ObjectMeta> labels = new ArrayList<>();
        ReentrantLock lock = lockFor(bucket, key);
        lock.lock();
        try {
            for (int i = 0; i < disks.size(); i++) {
                ObjectMeta label = labelOrNull(i, bucket, key, problems);
                if (label != null) {
                    labels.add(label);
                }
            }
        } finally {
            lock.unlock();
        }
        return labels;
    }

    private static List<ObjectMeta> labelsOf(OpenData[] open) {
        List<ObjectMeta> labels = new ArrayList<>();
        for (OpenData data : open) {
            if (data != null) {
                labels.add(data.meta());
            }
        }
        return labels;
    }

    /** A disk that lost the bucket, the label, the shard, or has a wrong shardIndex counts as one shard fewer. */
    private OpenData openOrNull(int disk, String bucket, String key, int[] problems) {
        try {
            if (!disks.get(disk).hasBucket(bucket)) {
                return null;
            }
            OpenData data = disks.get(disk).open(bucket, key);
            if (data != null && data.meta().shardIndex() != disk) {
                LOG.warn("   disk-{}: label of {}/{} has wrong shardIndex {}, ignoring", disk, bucket, key, data.meta().shardIndex());
                data.channel().close();
                problems[0]++;
                return null;
            }
            return data;
        } catch (CorruptLabelException e) {
            LOG.warn("   disk-{}: unreadable label of {}/{}, using the other disks ({})", disk, bucket, key, e.getMessage());
            problems[0]++;
            return null;
        } catch (IOException e) {
            LOG.warn("   disk-{}: could not open {}/{}, using the other disks ({})", disk, bucket, key, e.toString());
            problems[0]++;
            return null;
        }
    }

    private ObjectMeta labelOrNull(int disk, String bucket, String key, int[] problems) {
        try {
            if (!disks.get(disk).hasBucket(bucket)) {
                return null;
            }
            ObjectMeta label = disks.get(disk).label(bucket, key);
            if (label != null && label.shardIndex() != disk) {
                LOG.warn("   disk-{}: label of {}/{} has wrong shardIndex {}, ignoring", disk, bucket, key, label.shardIndex());
                problems[0]++;
                return null;
            }
            return label;
        } catch (CorruptLabelException e) {
            LOG.warn("   disk-{}: unreadable label of {}/{}, using the other disks ({})", disk, bucket, key, e.getMessage());
            problems[0]++;
            return null;
        } catch (IOException e) {
            LOG.warn("   disk-{}: could not read label of {}/{}, using the other disks ({})", disk, bucket, key, e.toString());
            problems[0]++;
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
