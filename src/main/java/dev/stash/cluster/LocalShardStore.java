package dev.stash.cluster;

import dev.stash.storage.*;
import java.io.*;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static dev.stash.cluster.ShardStore.*;

final class LocalShardStore implements ShardStore {
    final Path root;
    final LocalStore disk;

    LocalShardStore(Path root) {
        this.root = root;
        disk = new LocalStore(root);
    }

    boolean healthy() {
        try {
            return Files.isWritable(root) && Files.getFileStore(root).getUsableSpace() > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static InputStream reply(String data) {
        return new ByteArrayInputStream(data.getBytes(StandardCharsets.UTF_8));
    }

    @Override public InputStream call(Call q, InputStream body) throws IOException {
        String b = q.bucket(), k = q.key();
        if (q.op().equals("buckets")) {
            var names = new StringBuilder();
            for (var entry : disk.listBuckets())
                names.append(entry.name()).append(" ").append(entry.created()).append("\n");
            return reply(names.toString());
        }
        BucketName.validate(b);
        ObjectKey.validate(k);
        boolean exists = disk.hasBucket(b);
        if (q.op().equals("create")) {
            if (!exists) disk.createBucket(b);
            return reply(exists ? "exists" : "created");
        }
        if (!exists) return reply("absent");
        String tmp = "prepare-" + q.id();
        switch (q.op()) {
            case "drop" -> {
                for (var m : disk.listObjects(b,"")) {
                    if (!m.tombstone()) return reply("busy");
                    disk.delete(b,m.key());
                }
                disk.deleteBucket(b);
            }
            case "list" -> {
                var labels = new StringBuilder();
                for (var m : disk.listObjects(b,k)) labels.append(pack(m)).append("\n");
                return reply(labels.toString());
            }
            case "label" -> {
                var m = disk.label(b,k);
                return m == null ? reply("") : reply(pack(m));
            }
            case "peek" -> {
                var small = disk.readSmall(b,k,16384);
                if (small == null) return reply("");
                if (small.bytes() != null)
                    return reply(pack(small.meta())+"."+Base64.getEncoder().encodeToString(small.bytes()));
                return reply(pack(small.meta()));
            }
            case "read" -> {
                var data = disk.open(b,k);
                if (data == null) throw new IOException("missing shard");
                try {
                    if (!data.meta().dataFile().equals(q.id())) throw new IOException("version changed");
                    data.channel().position(q.offset());
                    return new FilterInputStream(Channels.newInputStream(data.channel())) {
                        long left = q.length();
                        @Override public int read(byte[] buf,int off,int len) throws IOException {
                            if (left == 0) return -1;
                            int n = super.read(buf,off,(int)Math.min(left,len));
                            if (n>0) left -= n;
                            return n;
                        }
                        @Override public int read() throws IOException {
                            byte[] one = new byte[1];
                            return read(one,0,1)<0 ? -1 : one[0]&255;
                        }
                    };
                } catch (IOException e) {
                    data.channel().close();
                    throw e;
                }
            }
            case "purge" -> disk.purgeTombstone(b,k,q.id());
            case "settle", "rollback" -> disk.settle(b,k,q.id(),q.op().equals("settle"));
            case "prepare", "commit", "abort" -> {
                if (!q.id().equals(UUID.fromString(q.id()).toString())) throw new IOException("bad upload id");
                if (q.op().equals("abort")) disk.forget(b,k,tmp);
                else if (q.op().equals("commit")) {
                    var m = ObjectMeta.readFrom(new InputStreamReader(body,StandardCharsets.UTF_8));
                    if (!k.equals(m.key())) throw new IOException("wrong key");
                    if (disk.install(b,m,tmp)) return reply("replaced");
                } else {
                    LocalStore.PendingWrite write;
                    try {
                        write = disk.begin(b,k,tmp);
                    } catch (FileAlreadyExistsException duplicate) {
                        body.transferTo(OutputStream.nullOutputStream());
                        return reply("ok");
                    }
                    try {
                        if (body instanceof ByteArrayInputStream) {
                            write.out().write(body.readAllBytes());
                        } else {
                            byte[] buf = new byte[131072];
                            int n;
                            while ((n = body.read(buf)) >= 0) write.out().write(buf,0,n);
                        }
                        disk.sealPrepared(write);
                    } catch (IOException | RuntimeException e) {
                        disk.abort(write,e);
                        throw e;
                    }
                }
            }
            default -> throw new IOException("unknown operation");
        }
        return reply("ok");
    }
}
