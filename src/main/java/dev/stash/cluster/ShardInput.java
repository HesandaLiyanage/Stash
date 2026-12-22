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
    private boolean parityOpened;

    ShardInput(Coordinator owner,String b,Coordinator.Selection selection,long start,long last,boolean scrub) throws IOException {
        this.owner = owner;
        bucket = b;
        selected = selection;
        meta = selection.meta();
        this.scrub = scrub;
        codec = ErasureCodec.forParams(meta.dataShards(),meta.parityShards(),meta.blockSize());
        int bufBlock = (int)Math.min(codec.blockSize(),Math.max(1L,meta.size()));
        pieces = codec.newShardBuffers(bufBlock);
        block = new byte[bufBlock];
        index = start / codec.blockSize();
        end = Math.min(last,meta.size()-1);
        try {
            for (int i : Coordinator.ALL) if (!selected.nodes().contains(i)) bad(i);
            if (start<=end) {
                open(false);
                load();
                pos = (int)(start%codec.blockSize());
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
        if (parity) parityOpened = true;
        var nodes = selected.nodes().stream().filter(i -> !attempted.contains(i) &&
                (scrub || parity || Coordinator.position(bucket,meta.key(),i)<4)).toList();
        attempted.addAll(nodes);
        long stride = 4L + codec.blockSize()/4;
        long offset = index*stride;
        long length = (end/codec.blockSize()+1)*stride-offset;
        streams.putAll(owner.parallel(nodes,i -> {
            InputStream raw = owner.open(i,bucket,selected,offset,length);
            return new DataInputStream(raw instanceof ByteArrayInputStream ? raw : new BufferedInputStream(raw,131072));
        }));
    }

    private enum ReadStatus { OK, BAD_CRC, IO_ERROR }

    private static ReadStatus readPiece(DataInputStream in, byte[] dst, int len, byte[] hdr, CRC32C crc) {
        try {
            in.readFully(hdr,0,4);
            int expected = ((hdr[0]&0xFF)<<24) | ((hdr[1]&0xFF)<<16) | ((hdr[2]&0xFF)<<8) | (hdr[3]&0xFF);
            in.readFully(dst,0,len);
            crc.reset();
            crc.update(dst,0,len);
            return expected==(int)crc.getValue() ? ReadStatus.OK : ReadStatus.BAD_CRC;
        } catch (IOException e) {
            return ReadStatus.IO_ERROR;
        }
    }

    private void load() throws IOException {
        int blockSize = codec.blockSize();
        int n = (int)Math.min(blockSize,meta.size()-index*blockSize);
        int len = codec.shardLength(n);
        var present = new boolean[6];
        int good=0;
        var crc = new CRC32C();
        byte[] hdr = new byte[4];
        if (len >= 65536 && !scrub) {
            int limitPiece = parityOpened ? 6 : 4;
            @SuppressWarnings("unchecked")
            java.util.concurrent.Future<ReadStatus>[] jobs = new java.util.concurrent.Future[6];
            int[] jobNodes = new int[6];
            DataInputStream[] jobStreams = new DataInputStream[6];
            int firstSync = -1;
            for (int piece=0;piece<limitPiece;piece++) {
                int node = meta.nodeOrder().charAt(piece)-'a';
                jobNodes[piece] = node;
                if (!attempted.contains(node)) continue;
                var in = streams.get(node);
                if (in==null) { bad(node); continue; }
                jobStreams[piece] = in;
                if (firstSync < 0) {
                    firstSync = piece;
                } else {
                    int p = piece;
                    jobs[p] = owner.submit(() -> readPiece(in, pieces[p], len, new byte[4], new CRC32C()));
                }
            }
            ReadStatus firstStatus = firstSync >= 0 ? readPiece(jobStreams[firstSync], pieces[firstSync], len, hdr, crc) : null;
            for (int piece=0;piece<limitPiece;piece++) {
                if (jobStreams[piece]==null) continue;
                ReadStatus status;
                if (piece == firstSync) {
                    status = firstStatus;
                } else {
                    try {
                        status = jobs[piece].get();
                    } catch (Exception e) {
                        status = ReadStatus.IO_ERROR;
                    }
                }
                int node = jobNodes[piece];
                if (status == ReadStatus.OK) {
                    good++;
                    present[piece] = true;
                } else if (status == ReadStatus.BAD_CRC) {
                    owner.rot.increment();
                    bad(node);
                } else {
                    streams.remove(node);
                    try { jobStreams[piece].close(); } catch (IOException ignored) {}
                    bad(node);
                }
            }
            if (good < 4 && !parityOpened) {
                open(true);
                for (int piece=4;piece<6;piece++) {
                    int node = meta.nodeOrder().charAt(piece)-'a';
                    if (!attempted.contains(node)) continue;
                    var in = streams.get(node);
                    if (in==null) { bad(node); continue; }
                    ReadStatus status = readPiece(in, pieces[piece], len, hdr, crc);
                    if (status == ReadStatus.OK) {
                        good++;
                        present[piece] = true;
                    } else if (status == ReadStatus.BAD_CRC) {
                        owner.rot.increment();
                        bad(node);
                    } else {
                        streams.remove(node);
                        try { in.close(); } catch (IOException ignored) {}
                        bad(node);
                    }
                }
            }
        } else {
            for (int piece=0;piece<6;piece++) {
                if (piece==4 && good<4) open(true);
                int node = meta.nodeOrder().charAt(piece)-'a';
                if (!attempted.contains(node)) continue;
                var in = streams.get(node);
                if (in==null) { bad(node); continue; }
                ReadStatus status = readPiece(in, pieces[piece], len, hdr, crc);
                if (status == ReadStatus.OK) {
                    good++;
                    present[piece]=true;
                } else if (status == ReadStatus.BAD_CRC) {
                    owner.rot.increment();
                    bad(node);
                } else {
                    streams.remove(node);
                    try { in.close(); } catch (IOException ignored) {}
                    bad(node);
                }
            }
        }
        if (good<4) throw owner.unavailable();
        codec.decode(pieces,present,n,block);
        pos = 0;
        limit = (int)Math.min(n,end-index*blockSize+1);
        index++;
    }

    @Override public int read() throws IOException {
        byte[] b = new byte[1];
        return read(b,0,1)<0 ? -1 : b[0]&255;
    }

    @Override public int read(byte[] dst,int off,int len) throws IOException {
        if (len==0) return 0;
        if (pos==limit) {
            if (index*codec.blockSize()>end) return -1;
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
