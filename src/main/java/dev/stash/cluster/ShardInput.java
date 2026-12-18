package dev.stash.cluster;

import dev.stash.erasure.ErasureCodec;
import dev.stash.storage.ObjectMeta;
import java.io.*;
import java.util.*;
import java.util.zip.CRC32C;

/** Streams data shards first. Each parity stream starts at the first block that needs it. */
final class ShardInput extends InputStream {
    private final Coordinator owner;
    private final String bucket;
    private final Coordinator.Selection selected;
    private final ObjectMeta meta;
    private final ErasureCodec codec;
    private final boolean scrub;
    private final Map<Integer,DataInputStream> streams = new HashMap<>();
    private final Set<Integer> attempted = new HashSet<>();
    private final byte[][] pieces;
    private final byte[] block;
    private final long end;
    private long index;
    private int pos,limit;
    private boolean degraded;

    ShardInput(Coordinator owner,String b,Coordinator.Selection selection,long start,long last,boolean scrub) throws IOException {
        this.owner = owner;
        bucket = b;
        selected = selection;
        meta = selection.meta();
        this.scrub = scrub;
        codec = new ErasureCodec(meta.dataShards(),meta.parityShards(),meta.blockSize());
        pieces = codec.newShardBuffers();
        block = new byte[codec.blockSize()];
        index = start / block.length;
        end = Math.min(last,meta.size()-1);
        try {
            for (int i : Coordinator.ALL) if (!selected.nodes().contains(i)) bad(i);
            if (start<=end) {
                open(false);
                load();
                pos = (int)(start%block.length);
            }
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private void bad(int node) {
        if (!degraded) owner.degraded.increment();
        degraded = true;
        if (!scrub || selected.nodes().contains(node)) owner.enqueue(bucket,meta,node);
    }

    private void open(boolean parity) {
        var nodes = selected.nodes().stream().filter(i -> !attempted.contains(i) &&
                (scrub || parity || Coordinator.position(bucket,meta.key(),i)<4)).toList();
        attempted.addAll(nodes);
        long stride = 4L + block.length/4;
        long offset = index*stride;
        long length = (end/block.length+1)*stride-offset;
        streams.putAll(owner.parallel(nodes,i -> new DataInputStream(owner.open(i,bucket,selected,offset,length))));
    }

    private void load() throws IOException {
        int n = (int)Math.min(block.length,meta.size()-index*block.length);
        int len = codec.shardLength(n);
        var present = new boolean[6];
        int good=0;
        var crc = new CRC32C();
        for (int piece=0;piece<6;piece++) {
            if (piece==4 && good<4) open(true);
            int node = meta.nodeOrder().charAt(piece)-'a';
            if (!attempted.contains(node)) continue;
            var in = streams.get(node);
            if (in==null) { bad(node); continue; }
            try {
                int expected = in.readInt();
                in.readFully(pieces[piece],0,len);
                crc.reset();
                crc.update(pieces[piece],0,len);
                if (expected!=(int)crc.getValue()) {
                    owner.rot.increment();
                    bad(node);
                    continue;
                }
                good++;
                present[piece]=true;
            } catch (IOException e) {
                streams.remove(node);
                in.close();
                bad(node);
            }
        }
        if (good<4) throw owner.unavailable();
        codec.decode(pieces,present,n,block);
        pos = 0;
        limit = (int)Math.min(n,end-index*block.length+1);
        index++;
    }

    @Override public int read() throws IOException {
        byte[] b = new byte[1];
        return read(b,0,1)<0 ? -1 : b[0]&255;
    }

    @Override public int read(byte[] dst,int off,int len) throws IOException {
        if (len==0) return 0;
        if (pos==limit) {
            if (index*block.length>end) return -1;
            load();
        }
        int n = Math.min(len,limit-pos);
        System.arraycopy(block,pos,dst,off,n);
        pos+=n;
        return n;
    }

    @Override public void close() throws IOException {
        IOException failure = null;
        for (var in : streams.values()) {
            try { in.close(); } catch (IOException e) { failure=e; }
        }
        streams.clear();
        if (failure!=null) throw failure;
    }
}
