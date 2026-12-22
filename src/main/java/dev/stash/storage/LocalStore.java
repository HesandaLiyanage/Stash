package dev.stash.storage;

import dev.stash.storage.error.CorruptLabelException;
import dev.stash.storage.error.StorageException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static dev.stash.storage.error.StorageException.Reason.*;

/**
 * Buckets and objects in one disk folder. Knows nothing about HTTP or erasure coding: the data file is opaque
 * bytes (in Stash, one shard of the object; see {@code ErasureStore}, which runs one LocalStore per disk folder).
 *
 * <pre>
 * root/
 *   photos/                    bucket = folder
 *     3b7e...a9/               object folder = SHA-256 of the key (any key becomes 64 safe characters)
 *       meta                   the label: key, size, etag, ..., dataFile=data-0001734...-5c1d...
 *       data-0001734...-5c1d   the bytes; every upload gets a new name (its version id)
 * </pre>
 *
 * The rule that keeps objects consistent: bytes are written to a new data file first ({@link #begin},
 * {@link #seal}), and the object only changes when "meta" is replaced by one atomic rename ({@link #commit}).
 * A reader therefore sees the whole old version or the whole new one, and a crash can at worst leave an
 * unreferenced data file behind.
 */
public final class LocalStore {

    private static final Logger LOG = LoggerFactory.getLogger(LocalStore.class);
    private static final String META = "meta";

    private final Path root;

    /**
     * Serialises the short "swap meta + delete old data" step per object folder on this node, so two
     * overwrites of the same key cannot each delete the other's data file. Uploads stream outside the lock.
     */
    private final ReentrantLock[] locks = new ReentrantLock[64];

    public LocalStore(Path root) {
        this.root = root;
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new ReentrantLock();
        }
    }

    /** An open data file and the label that points to it. The caller must close the channel. */
    public record OpenData(ObjectMeta meta, FileChannel channel) {
    }

    /** A label plus optional inlined shard bytes for small objects read in a single pass. */
    public record SmallData(ObjectMeta meta, byte[] bytes) {
    }

    /** A data file being written by {@link #begin}; finish it with {@link #seal} then {@link #commit}, or {@link #abort}. */
    public static final class PendingWrite {
        private final Path dir;
        private Path data;
        private final FileOutputStream file;
        private boolean sealed;

        private PendingWrite(Path dir, Path data, FileOutputStream file) {
            this.dir = dir;
            this.data = data;
            this.file = file;
        }

        /** Where the bytes go. Not buffered: write in large chunks. */
        public OutputStream out() {
            return file;
        }

        public String dataFile() {
            return data.getFileName().toString();
        }
    }

    // ---- buckets ----

    public void createBucket(String bucket) throws IOException {
        BucketName.validate(bucket);
        try {
            Files.createDirectory(root.resolve(bucket));
            fsyncDir(root);   // the new name "photos/" is on disk before we say "created"
            LOG.debug("   created folder {}/", bucket);
        } catch (FileAlreadyExistsException e) {
            throw new StorageException(BUCKET_EXISTS, "Bucket already exists: " + bucket);
        }
    }

    public void deleteBucket(String bucket) throws IOException {
        Path dir = bucketDir(bucket);
        try {
            Files.delete(dir);
            fsyncDir(root);
            LOG.debug("   removed folder {}/", bucket);
        } catch (DirectoryNotEmptyException e) {
            throw new StorageException(BUCKET_NOT_EMPTY, "The bucket you tried to delete is not empty: " + bucket);
        }
    }

    /** A bucket as ListBuckets shows it. */
    public record BucketInfo(String name, Instant created) {
    }

    /** Every bucket on this node, sorted by name. */
    public List<BucketInfo> listBuckets() throws IOException {
        List<BucketInfo> buckets = new ArrayList<>();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(root, Files::isDirectory)) {
            for (Path dir : dirs) {
                String name = dir.getFileName().toString();
                if (BucketName.isValid(name)) {   // skip stray folders such as ".Trash"
                    buckets.add(new BucketInfo(name, Files.readAttributes(dir, BasicFileAttributes.class)
                            .creationTime().toInstant().truncatedTo(ChronoUnit.SECONDS)));
                }
            }
        }
        buckets.sort(Comparator.comparing(BucketInfo::name));
        LOG.debug("   found   {} buckets", buckets.size());
        return buckets;
    }

    /**
     * Labels of every object in the bucket whose key starts with {@code prefix}, sorted by key the way S3
     * sorts (by UTF-8 bytes). The folder names are hashes, so this has to open every label in the bucket.
     */
    public List<ObjectMeta> listObjects(String bucket, String prefix) throws IOException {
        Path dir = bucketDir(bucket);
        List<ObjectMeta> found = new ArrayList<>();
        int labels = 0;
        try (DirectoryStream<Path> objects = Files.newDirectoryStream(dir)) {
            for (Path objectDir : objects) {
                ObjectMeta meta;
                try {
                    meta = readMeta(objectDir);   // null: first upload still writing, or just deleted
                } catch (CorruptLabelException e) {
                    LOG.warn("   skipped {}: {}", show(objectDir), e.getMessage());   // one bad label must not hide the rest
                    continue;
                }
                if (meta != null) {
                    labels++;
                    if (meta.key().startsWith(prefix)) {
                        found.add(meta);
                    }
                }
            }
        }
        found.sort((a, b) -> compareUtf8(a.key(), b.key()));
        LOG.debug("   read    {} labels in {}/  ({} match prefix \"{}\")", labels, bucket, found.size(), prefix);
        return found;
    }

    /** Compares as UTF-8 bytes would. Same as comparing code points, which differs from String.compareTo. */
    public static int compareUtf8(String a, String b) {
        return Arrays.compare(a.codePoints().toArray(), b.codePoints().toArray());
    }

    // ---- objects ----

    /**
     * Step 1 of a write: creates the object folder if needed and a new, empty data file named {@code dataFile}.
     * Nothing a reader can see changes until {@link #commit}.
     */
    public PendingWrite begin(String bucket, String key, String dataFile) throws IOException {
        Path dir = objectDir(bucket, key);
        Path data = dir.resolve(dataFile);
        return new PendingWrite(dir, data, openNew(dir, data));
    }

    /**
     * Step 2: the bytes and the file's name are on the disk, not only in the OS cache. Closes the file.
     * Separate from {@link #commit} so a caller writing several folders can make every data file durable
     * before switching any label.
     */
    public void seal(PendingWrite write) throws IOException {
        try (FileOutputStream file = write.file) {
            file.getFD().sync();
        }
        fsyncDir(write.dir);
        write.sealed = true;
        LOG.debug("   wrote   {}  ({} bytes)", show(write.data), Files.size(write.data));
    }

    /** Syncs a staged prepare-* shard file; install() renames it and syncs the object directory once with meta. */
    public void sealPrepared(PendingWrite write) throws IOException {
        try (FileOutputStream file = write.file) {
            file.getFD().sync();
        }
        write.sealed = true;
    }

    /**
     * Step 3: switches the label to the sealed data file. The rename is the commit point:
     * <ul>
     *   <li>failure before it: the label still points to the old version, so delete our data file and fail;</li>
     *   <li>failure after it (the folder sync): the label may point to our file, so keep it and fail,
     *       because we can't promise the new version survives a crash;</li>
     *   <li>once synced, the write has succeeded, whatever happens to the old data file.</li>
     * </ul>
     */
    public void commit(PendingWrite write, ObjectMeta meta) throws IOException {
        if (!write.sealed || !meta.dataFile().equals(write.dataFile())) {
            throw new IllegalStateException("commit needs the sealed data file the label names: " + write.dataFile());
        }
        switchLabel(write.dir, meta, () -> Files.deleteIfExists(write.data), () -> deleteIfEmpty(write.dir));
    }

    /** Undoes {@link #begin}: closes and deletes the data file. Problems are attached to {@code failure}. */
    public void nameSealed(PendingWrite write, String version) throws IOException {
        if (!write.sealed) throw new IllegalStateException("unsealed shard");
        write.data = Files.move(write.data, write.dir.resolve(version), StandardCopyOption.ATOMIC_MOVE);
        fsyncDir(write.dir);
    }

    public void publish(PendingWrite write, ObjectMeta meta) throws IOException {
        if (!write.sealed || !write.dataFile().equals(meta.dataFile())) throw new IllegalStateException();
        switchLabel(write.dir, meta);
    }

    public void discardPrevious(PendingWrite write, ObjectMeta previous) {
        if (previous != null) tidyAfterCommit("old shard", () ->
                Files.deleteIfExists(write.dir.resolve(previous.dataFile())));
    }

    /** A prepared file has no authority until its label is durable. */
    public boolean install(String bucket, ObjectMeta next, String temporary) throws IOException {
        var dir = objectDir(bucket, next.key());
        var lock = lockFor(dir);
        lock.lock();
        try {
            var current = readMetaOrNullIfCorrupt(dir);
            if (current != null && current.dataFile().compareTo(next.dataFile()) > 0)
                throw new IOException("newer version installed");
            if (next.tombstone()) {
                try {
                    Files.createDirectory(dir);
                    fsyncDir(dir.getParent());
                } catch (FileAlreadyExistsException exists) {
                    if (!Files.isDirectory(dir)) throw exists;
                }
            } else {
                var source = dir.resolve(temporary);
                var target = dir.resolve(next.dataFile());
                if (Files.exists(source)) {
                    Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                }
                if (!Files.isRegularFile(target)) throw new IOException("missing prepared shard");
            }
            Path previous = dir.resolve("previous-" + next.dataFile());
            if (current != null && !current.dataFile().equals(next.dataFile()) && !Files.exists(previous)) {
                // An atomic label replacement leaves this name pointing at the old inode.
                // Until the coordinator settles publication, both data files must survive.
                Files.createLink(previous, dir.resolve(META));
                fsyncDir(dir);
            }
            switchLabel(dir, next);
            return Files.exists(previous);
        } finally {
            lock.unlock();
        }
    }

    public void settle(String bucket, String key, String version, boolean published) throws IOException {
        if (!version.matches("data-[0-9]{13}-[0-9a-f-]{36}")) throw new IOException("invalid version");
        Path dir = objectDir(bucket,key);
        var lock = lockFor(dir);
        lock.lock();
        try {
            Path previous = dir.resolve("previous-" + version);
            if (!Files.isRegularFile(previous)) return;
            ObjectMeta current = readMeta(dir);
            if (current == null || current.dataFile().compareTo(version) < 0) return;
            ObjectMeta old;
            try (var reader = Files.newBufferedReader(previous,StandardCharsets.UTF_8)) {
                old = ObjectMeta.readFrom(reader);
            }
            if (!old.key().equals(key) || old.dataFile().compareTo(version)>=0)
                throw new IOException("inconsistent previous version");
            if (!published && current.dataFile().equals(version)) {
                if (!old.tombstone() && !Files.isRegularFile(dir.resolve(old.dataFile())))
                    throw new IOException("missing rollback shard");
                Files.move(previous,dir.resolve(META),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                fsyncDir(dir);
                Files.deleteIfExists(dir.resolve(version));
            } else {
                Files.deleteIfExists(previous);
                Files.deleteIfExists(dir.resolve(old.dataFile()));
            }
            fsyncDir(dir);
        } finally {
            lock.unlock();
        }
    }

    public void forget(String bucket, String key, String tmp) throws IOException {
        var dir = objectDir(bucket, key);
        if (tmp.matches("prepare-[a-f0-9-]{36}")) Files.deleteIfExists(dir.resolve(tmp));
        deleteIfEmpty(dir);
    }

    public void abort(PendingWrite write, Throwable failure) {
        cleanUp(failure, write.file::close, () -> Files.deleteIfExists(write.data), () -> deleteIfEmpty(write.dir));
    }

    /**
     * Opens the current version: its label and its data file. Once open, the file keeps reading this version
     * even if an overwrite deletes it.
     *
     * @return null if the key has no label in this folder
     * @throws CorruptLabelException if the label can't be read
     */
    public OpenData open(String bucket, String key) throws IOException {
        Path dir = objectDir(bucket, key);
        for (int attempt = 0; attempt < 3; attempt++) {
            ObjectMeta meta = readMeta(dir);
            if (meta == null) {
                return null;
            }
            try {
                return new OpenData(meta, FileChannel.open(dir.resolve(meta.dataFile()), StandardOpenOption.READ));
            } catch (NoSuchFileException e) {
                // overwritten or deleted between reading the label and opening the data: read the label again
            }
        }
        throw new IOException("Object kept changing while being opened: " + key);
    }

    /** Reads the label once and, for small live objects, its shard bytes in the same pass. */
    public SmallData readSmall(String bucket, String key, int maxSize) throws IOException {
        Path dir = objectDir(bucket, key);
        for (int attempt = 0; attempt < 3; attempt++) {
            ObjectMeta meta = readMeta(dir);
            if (meta == null) return null;
            if (meta.tombstone() || meta.size() > maxSize) return new SmallData(meta, null);
            try {
                return new SmallData(meta, Files.readAllBytes(dir.resolve(meta.dataFile())));
            } catch (NoSuchFileException e) {
                // overwritten or deleted between reading the label and reading the shard: retry
            }
        }
        throw new IOException("Object kept changing while being opened: " + key);
    }

    /**
     * The current label, or null if the key has none in this folder.
     *
     * @throws CorruptLabelException if the label can't be read
     */
    public ObjectMeta label(String bucket, String key) throws IOException {
        return readMeta(objectDir(bucket, key));
    }

    /** Whether this disk folder exists (a lost disk doesn't until {@link #createRoot} or {@link #recover}). */
    public boolean exists() {
        return Files.isDirectory(root);
    }

    /** Creates this disk folder, durably, if it is missing. */
    public void createRoot() throws IOException {
        createDurably(root);
    }

    /** Whether the bucket folder exists here. */
    public boolean hasBucket(String bucket) {
        BucketName.validate(bucket);
        return Files.isDirectory(root.resolve(bucket));
    }

    /** A delayed scanner request must never remove a subsequent PUT. */
    public void purgeTombstone(String bucket, String key, String version) throws IOException {
        Path dir = objectDir(bucket, key);
        var lock = lockFor(dir);
        lock.lock();
        try {
            ObjectMeta current = readMeta(dir);
            if (current != null && current.tombstone() && current.dataFile().equals(version)
                    && !Files.exists(dir.resolve("previous-" + version))) {
                delete(bucket, key);
            }
        } finally {
            lock.unlock();
        }
    }

    /** Deleting a key that does not exist is not an error (same as S3). */
    public void delete(String bucket, String key) throws IOException {
        Path dir = objectDir(bucket, key);
        ReentrantLock lock = lockFor(dir);
        lock.lock();
        try {
            ObjectMeta meta = readMeta(dir);
            if (meta == null) {
                LOG.debug("   nothing to delete");
                return;
            }
            Files.delete(dir.resolve(META));                   // the object is gone from this moment
            fsyncDir(dir);                                     // ... also after a crash, before we say "deleted"
            tidyAfterCommit(show(meta.dataFile()), () -> {
                Files.deleteIfExists(dir.resolve(meta.dataFile()));
                LOG.debug("   removed {} and {}", show(dir.resolve(META)), show(meta.dataFile()));
                deleteIfEmpty(dir);   // not empty = a concurrent upload of the same key is writing; leave it the folder
            });
        } finally {
            lock.unlock();
        }
    }

    /**
     * Atomically points the folder's label at {@code meta.dataFile()}, then removes the previous data file.
     * {@code undoBeforeRename} runs if the switch fails before the rename (see {@link #commit}).
     */
    private void switchLabel(Path dir, ObjectMeta meta, CleanupStep... undoBeforeRename) throws IOException {
        ReentrantLock lock = lockFor(dir);
        lock.lock();
        try {
            ObjectMeta old;
            Path tmp = null;
            boolean renamed = false;
            try {
                old = readMetaOrNullIfCorrupt(dir);
                tmp = writeTmpMeta(dir, meta);
                Files.move(tmp, dir.resolve(META), StandardCopyOption.ATOMIC_MOVE);
                renamed = true;
                fsyncDir(dir);   // the rename is on disk: from here the new version survives a crash
            } catch (IOException | RuntimeException e) {
                Path leftoverTmp = tmp;   // set only if the rename itself failed
                CleanupStep removeTmp = () -> {
                    if (leftoverTmp != null) {
                        Files.deleteIfExists(leftoverTmp);
                    }
                };
                cleanUp(e, removeTmp);
                if (!renamed) {
                    cleanUp(e, undoBeforeRename);   // after the rename the label may point to our data file: keep it
                }
                throw e;
            }
            LOG.debug("   label   {}  now points to {}", show(dir.resolve(META)), show(meta.dataFile()));
            if (undoBeforeRename.length > 0 && old != null && !old.dataFile().equals(meta.dataFile())) {
                tidyAfterCommit("old version " + show(old.dataFile()), () -> {
                    Files.deleteIfExists(dir.resolve(old.dataFile()));
                    LOG.debug("   removed old version {}", show(old.dataFile()));
                });
            }
        } finally {
            lock.unlock();
        }
    }

    // ---- recovery helpers for a caller that spans several folders ----

    /** One object folder as recovery sees it. {@code label} is null when missing or unreadable. */
    public record FolderState(String folder, ObjectMeta label, boolean corruptLabel, List<String> dataFiles) {
    }

    /** Every object folder of a bucket in this disk folder; empty if the bucket folder is missing. */
    public List<FolderState> scan(String bucket) throws IOException {
        Path bucketDir = root.resolve(bucket);
        if (!Files.isDirectory(bucketDir)) {
            return List.of();
        }
        List<FolderState> states = new ArrayList<>();
        for (Path dir : subfolders(bucketDir)) {
            ObjectMeta label = null;
            boolean corrupt = false;
            try {
                label = readMeta(dir);
            } catch (CorruptLabelException e) {
                corrupt = true;
            }
            List<String> data;
            try (var listing = Files.list(dir)) {
                data = listing.map(f -> f.getFileName().toString()).filter(n -> n.startsWith("data-")).sorted().toList();
            }
            states.add(new FolderState(dir.getFileName().toString(), label, corrupt, data));
        }
        return states;
    }

    /** Points an object folder's label at a data file that is already there and synced (rolling a commit forward). */
    public void relabel(String bucket, String folder, ObjectMeta meta) throws IOException {
        Path dir = root.resolve(bucket).resolve(folder);
        if (!Files.exists(dir.resolve(meta.dataFile()))) {
            throw new IllegalStateException("no " + meta.dataFile() + " in " + show(dir));
        }
        switchLabel(dir, meta);
    }

    /** Removes an object folder's label, data files and the folder itself (finishing a delete). */
    public void removeObjectFolder(String bucket, String folder) throws IOException {
        Path dir = root.resolve(bucket).resolve(folder);
        ReentrantLock lock = lockFor(dir);
        lock.lock();
        try {
            Files.deleteIfExists(dir.resolve(META));
            fsyncDir(dir);
            try (var listing = Files.list(dir)) {
                for (Path file : listing.toList()) {
                    Files.delete(file);
                }
            }
            deleteIfEmpty(dir);
        } finally {
            lock.unlock();
        }
    }

    // ---- crash recovery ----

    /** What {@link #recover()} cleaned up. */
    public record Recovery(int tmpLabels, int orphanDataFiles, int emptyFolders, int corruptLabels) {
    }

    /**
     * Creates the data folder if needed and removes what a crash can leave behind: half-written labels
     * ("meta.tmp-..."), data files no label points to, and empty object folders.
     *
     * <p>Must run before the node serves requests: it takes no locks and assumes no upload is in progress.
     * It only removes files no label points to, so it never deletes an object. A folder whose label can't be
     * read is left untouched. Removals are not synced: if a crash undoes one, the next start removes it again.
     */
    public Recovery recover() throws IOException {
        createDurably(root);
        int tmpLabels = 0, orphans = 0, emptyFolders = 0, corrupt = 0;
        for (Path bucket : subfolders(root)) {
            if (!BucketName.isValid(bucket.getFileName().toString())) {
                continue;   // not ours (".Trash" and the like)
            }
            for (Path dir : subfolders(bucket)) {
                ObjectMeta meta;
                try {
                    meta = readMeta(dir);
                } catch (CorruptLabelException e) {
                    LOG.warn("recovery: kept {} untouched: {}", show(dir), e.getMessage());
                    corrupt++;
                    continue;
                }
                List<Path> files;
                try (var listing = Files.list(dir)) {
                    files = listing.toList();
                }
                boolean unresolved = files.stream().anyMatch(f -> f.getFileName().toString().startsWith("previous-data-"));
                for (Path file : files) {
                    String name = file.getFileName().toString();
                    if (name.startsWith(META + ".tmp-") || name.startsWith("prepare-")) {
                        Files.delete(file);
                        tmpLabels++;
                    } else if (!unresolved && name.startsWith("data-") && (meta == null || !name.equals(meta.dataFile()))) {
                        Files.delete(file);
                        orphans++;
                    } else if (!name.equals(META) && !name.startsWith("previous-data-") && !name.startsWith("data-")) {
                        LOG.warn("recovery: kept unknown file {}", show(file));
                    }
                }
                if (deleteIfEmpty(dir)) {   // not empty = holds a live object
                    emptyFolders++;
                }
            }
        }
        Recovery result = new Recovery(tmpLabels, orphans, emptyFolders, corrupt);
        LOG.info("recovery {}: removed {} tmp labels, {} orphan data files, {} empty folders; kept {} unreadable labels",
                root.getFileName(), tmpLabels, orphans, emptyFolders, corrupt);
        return result;
    }

    /**
     * Creates the folder and any missing parents, then syncs the parent of each folder it created, so every new
     * name (not only the last one) survives a crash. Folders that already existed are left as they are.
     */
    private static void createDurably(Path dir) throws IOException {
        List<Path> missing = new ArrayList<>();
        for (Path p = dir.toAbsolutePath(); p != null && !Files.isDirectory(p); p = p.getParent()) {
            missing.add(p);
        }
        Files.createDirectories(dir);
        for (Path created : missing) {
            fsyncDir(created.getParent());
        }
    }

    private static List<Path> subfolders(Path dir) throws IOException {
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, Files::isDirectory)) {
            List<Path> folders = new ArrayList<>();
            stream.forEach(folders::add);
            return folders;
        }
    }

    // ---- helpers ----

    private Path bucketDir(String bucket) {
        BucketName.validate(bucket);
        Path dir = root.resolve(bucket);
        if (!Files.isDirectory(dir)) {
            throw new StorageException(NO_SUCH_BUCKET, "The specified bucket does not exist: " + bucket);
        }
        return dir;
    }

    private Path objectDir(String bucket, String key) {
        ObjectKey.validate(key);
        byte[] hash = digest("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        return bucketDir(bucket).resolve(HexFormat.of().formatHex(hash));
    }

    /**
     * Creates the object folder if needed; retries once if a concurrent delete removed the empty folder.
     * The bucket folder is synced every time: a folder that already exists may have just been created by a
     * concurrent upload that hasn't synced it yet, and there is no way to tell.
     */
    private static FileOutputStream openNew(Path dir, Path data) throws IOException {
        for (int attempt = 0; ; attempt++) {
            boolean created = false;
            try {
                Files.createDirectory(dir);
                created = true;
            } catch (FileAlreadyExistsException existing) {
                if (!Files.isDirectory(dir)) throw existing;
            }
            if (created || !Files.exists(dir.resolve(META))) {
                fsyncDir(dir.getParent());
            }
            try {
                return new FileOutputStream(Files.createFile(data).toFile());
            } catch (NoSuchFileException e) {
                if (attempt == 1) {
                    throw e;
                }
            }
        }
    }

    /**
     * Makes the folder's list of names durable: created, renamed and deleted entries. fsync on a file only
     * covers the file's bytes, not its name in the folder.
     * (On macOS fsync does not flush the drive's own cache; Linux, where nodes run, is the target.)
     */
    private static void fsyncDir(Path dir) throws IOException {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    /** One step of undoing a failed operation. */
    interface CleanupStep {
        void run() throws IOException;
    }

    /**
     * Runs every step even if one fails, and never lets a cleanup failure replace the original one:
     * it is attached to {@code failure} (shown as "Suppressed:" in the stack trace) instead.
     */
    static void cleanUp(Throwable failure, CleanupStep... steps) {
        for (CleanupStep step : steps) {
            try {
                step.run();
            } catch (IOException | RuntimeException e) {
                failure.addSuppressed(e);
            }
        }
    }

    /** @return true if the folder was empty and is now gone */
    private static boolean deleteIfEmpty(Path dir) throws IOException {
        try {
            return Files.deleteIfExists(dir);
        } catch (DirectoryNotEmptyException e) {
            return false;   // still in use
        }
    }

    /**
     * Runs tidy-up steps after the commit point. The request has already succeeded, so a failure here is
     * only a leftover: logged as a WARN, and recovery removes it at the next start.
     */
    private void tidyAfterCommit(String what, CleanupStep step) {
        try {
            step.run();
        } catch (IOException | RuntimeException e) {
            LOG.warn("   could not remove {} ({}); recovery will", what, e.toString());
        }
    }

    /** Like {@link #readMeta}, but a corrupt label counts as none: it is about to be replaced. */
    private static ObjectMeta readMetaOrNullIfCorrupt(Path dir) throws IOException {
        try {
            return readMeta(dir);
        } catch (CorruptLabelException e) {
            return null;
        }
    }

    /** The current label, or null if the object does not exist. */
    private static ObjectMeta readMeta(Path dir) throws IOException {
        try (Reader in = Files.newBufferedReader(dir.resolve(META), StandardCharsets.UTF_8)) {
            return ObjectMeta.readFrom(in);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /** Writes the label to a new temp file and syncs it; the caller renames it over "meta". Deletes it on failure. */
    private static Path writeTmpMeta(Path dir, ObjectMeta meta) throws IOException {
        Path tmp = dir.resolve(META + ".tmp-" + UUID.randomUUID());
        try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
             Writer out = Channels.newWriter(channel, StandardCharsets.UTF_8)) {
            meta.writeTo(out);
            out.flush();
            channel.force(true);
        } catch (IOException | RuntimeException e) {
            cleanUp(e, () -> Files.deleteIfExists(tmp));
            throw e;
        }
        return tmp;
    }

    /** Path relative to the data folder, shortened for log lines. */
    private String show(Path file) {
        return show(root.relativize(file).toString());
    }

    /** Shortens the 64-character key hash and the random data-file id to their first 8 characters. */
    private static String show(String name) {
        return name.replaceAll("([0-9a-f]{8})[0-9a-f]{56}", "$1…")
                .replaceAll("data-(\\d{13}-[0-9a-f]{8})-[0-9a-f-]{27}", "data-$1…");
    }

    private ReentrantLock lockFor(Path dir) {
        return locks[Math.floorMod(dir.hashCode(), locks.length)];
    }

    private static MessageDigest digest(String algorithm) {
        try {
            return MessageDigest.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(algorithm + " is always available in the JDK", e);
        }
    }
}
