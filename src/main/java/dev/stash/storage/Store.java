package dev.stash.storage;

import dev.stash.erasure.ErasureStore.StoredObject;
import java.io.*;
import java.util.List;

public interface Store {
    void recover() throws IOException;
    void createBucket(String bucket) throws IOException;
    void deleteBucket(String bucket) throws IOException;
    List<LocalStore.BucketInfo> listBuckets() throws IOException;
    List<ObjectMeta> listObjects(String bucket, String prefix) throws IOException;
    ObjectMeta put(String bucket, String key, String type, InputStream body) throws IOException;
    StoredObject get(String bucket, String key) throws IOException;
    ObjectMeta head(String bucket, String key) throws IOException;
    void delete(String bucket, String key) throws IOException;
}
