package dev.stash.cluster;

import dev.stash.storage.ObjectMeta;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** One request per stream. Control fields are encoded independently of object bytes. */
interface ShardStore {
    record Call(String op, String bucket, String key, String id, long offset, long length) {
        Call(String op, String bucket, String key) { this(op,bucket,key,"",0,0); }
        String encode() {
            return String.join(".",op,b64(bucket),b64(key),b64(id),""+offset,""+length);
        }
        static Call parse(String wire) {
            var a = wire.split("[.]");
            return new Call(a[0],decode(a[1]),decode(a[2]),decode(a[3]),Long.parseLong(a[4]),Long.parseLong(a[5]));
        }
    }
    InputStream call(Call call, InputStream body) throws IOException;
    default InputStream read(Call call) throws IOException { return call(call,InputStream.nullInputStream()); }
    default String text(Call call) throws IOException {
        try (var in = read(call)) { return new String(in.readAllBytes(), StandardCharsets.UTF_8); }
    }
    default boolean up() { return true; }

    static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
    static String decode(String s) {
        return new String(Base64.getUrlDecoder().decode(s),StandardCharsets.UTF_8);
    }
    static String pack(ObjectMeta m) throws IOException {
        var w = new StringWriter();
        m.writeTo(w);
        return b64(w.toString());
    }
    static ObjectMeta unpack(String s) throws IOException {
        return ObjectMeta.readFrom(new StringReader(decode(s)));
    }
}
