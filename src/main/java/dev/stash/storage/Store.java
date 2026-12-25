package dev.stash.storage;

import dev.stash.storage.LocalStore.BucketInfo;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;

/**
 * High-level bucket and object operations seen by the S3 HTTP controllers.
 * Implemented by {@code ErasureStore} (single node, 6 local folders) and later by
 * {@code Coordinator} (6-node cluster). Controllers never need to know which one is behind it.
 */
public interface Store {

    /** An open object: its label and a stream of its bytes. The caller must close {@code body}. */
    record StoredObject(ObjectMeta meta, InputStream body) {
    }

    void createBucket(String bucket) throws IOException;

    void deleteBucket(String bucket) throws IOException;

    List<BucketInfo> listBuckets() throws IOException;

    List<ObjectMeta> listObjects(String bucket, String prefix) throws IOException;

    ObjectMeta put(String bucket, String key, String contentType, InputStream body) throws IOException;

    StoredObject get(String bucket, String key) throws IOException;

    ObjectMeta head(String bucket, String key) throws IOException;

    void delete(String bucket, String key) throws IOException;

    void recover() throws IOException;
}
