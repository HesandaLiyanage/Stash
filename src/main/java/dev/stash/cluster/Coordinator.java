package dev.stash.cluster;

import dev.stash.api.error.S3Exception;
import dev.stash.erasure.*;
import dev.stash.erasure.ErasureStore.StoredObject;
import dev.stash.storage.*;
import dev.stash.storage.LocalStore.BucketInfo;
import dev.stash.storage.error.StorageException;
import java.io.*;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.zip.CRC32C;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.*;
import org.eclipse.jetty.util.Callback;
import org.slf4j.LoggerFactory;
import static dev.stash.cluster.ShardStore.*;
import static dev.stash.storage.error.StorageException.Reason.*;

public final class Coordinator implements Store, AutoCloseable {
    static final int R=4, W=5;
    private static final String IDS = "abcdef";
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofMillis(500)).build();
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService timers = Executors.newScheduledThreadPool(2,Thread.ofVirtual().factory());
    private final ShardStore[] peers = new ShardStore[6];
    private final LocalShardStore local;
    private final String secret;
    private final int self;
    private final AtomicLong clock = new AtomicLong();
    private final LongAdder transitions = new LongAdder(), failures = new LongAdder(), healed = new LongAdder();
    final LongAdder rot = new LongAdder(), degraded = new LongAdder();
    private final BlockingQueue<Repair> repairs = new ArrayBlockingQueue<>(1024);
    private final Set<Repair> queued = ConcurrentHashMap.newKeySet();

    public Coordinator(Path root,String id,List<String> urls,String secret) {
        self = IDS.indexOf(id);
        if (id.length()!=1 || self<0 || urls.size()!=6 || new HashSet<>(urls).size()!=6 || secret==null || secret.isBlank())
            throw new IllegalArgumentException("Need six unique endpoints, node a-f and STASH_INTERNAL_SECRET");
        this.secret = secret;
        local = new LocalShardStore(root);
        for (int i=0;i<6;i++) peers[i] = i==self ? local : new RemoteShardStore(client,urls.get(i),IDS.substring(i,i+1),secret,transitions);
    }

    @Override public void recover() throws IOException {
        local.disk.recover();
    }

    public void start() {
        timers.scheduleWithFixedDelay(() -> {
            for (var p : peers) if (p instanceof RemoteShardStore remote) pool.submit(remote::probe);
        },1,1,TimeUnit.SECONDS);
        pool.submit(this::repairLoop);
        pool.submit(this::scanLoop);
    }

    @Override public void close() {
        timers.shutdownNow();
        pool.shutdownNow();
        client.shutdownNow();
    }

    public String nodeId() { return IDS.substring(self,self+1); }
    public boolean healthy() { return local.healthy(); }
    public int live() { return (int)Arrays.stream(peers).filter(ShardStore::up).count(); }

    public String metrics() {
        return "stash_live_nodes "+live()+"\nstash_transitions_total "+transitions+"\nstash_quorum_failures_total "+failures+
                "\nstash_degraded_reads_total "+degraded+"\nstash_bit_rot_total "+rot+"\nstash_healed_total "+healed+"\n";
    }

    public void internal(Request request, Response response, Callback cb) {
        String supplied = request.getHeaders().get("X-Stash-Secret");
        if (supplied==null || !MessageDigest.isEqual(secret.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8))) {
            response.setStatus(403);
            cb.succeeded();
            return;
        }
        // A cached address may belong to another live member after a restart.
        // Reject before opening the shared per-upload temporary filename.
        if (!nodeId().equals(request.getHeaders().get("X-Stash-Target"))) {
            response.setStatus(421);
            cb.succeeded();
            return;
        }
        try (var in = local.call(Call.parse(request.getHeaders().get("X-Stash-Call")),Content.Source.asInputStream(request))) {
            var out = Content.Sink.asOutputStream(response);
            if (in instanceof ByteArrayInputStream) {
                out.write(in.readAllBytes());
            } else {
                byte[] buf = new byte[131072];
                int n;
                while ((n = in.read(buf)) >= 0) out.write(buf,0,n);
            }
            out.close();
            cb.succeeded();
        } catch (Exception e) {
            if (response.isCommitted()) cb.failed(e);
            else {
                response.setStatus(503);
                cb.succeeded();
            }
        }
    }

    static int position(String b,String k,int node) {
        return Math.floorMod(node - Math.floorMod((b+"/"+k).hashCode(),6),6);
    }
    static String order(String b,String k) {
        int start = Math.floorMod((b+"/"+k).hashCode(),6);
        return IDS.substring(start)+IDS.substring(0,start);
    }

    S3Exception unavailable() {
        failures.increment();
        return new S3Exception(503,"SlowDown","Insufficient healthy shards. Retry later.");
    }

    interface Task<T> { T run(int node) throws Exception; }

    <T> Future<T> submit(Callable<T> task) { return pool.submit(task); }

    <T> Map<Integer,T> parallel(Collection<Integer> nodes,Task<T> task) {
        Map<Integer,Future<T>> jobs = new LinkedHashMap<>();
        for (int i : nodes) if (peers[i].up()) jobs.put(i,pool.submit(() -> task.run(i)));
        Map<Integer,T> replies = new LinkedHashMap<>();
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(6);
        for (var entry : jobs.entrySet()) {
            try {
                var result = entry.getValue().get(Math.max(0,deadline-System.nanoTime()),TimeUnit.NANOSECONDS);
                if (result!=null) replies.put(entry.getKey(),result);
            } catch (ExecutionException | TimeoutException e) {
                entry.getValue().cancel(true);
                LoggerFactory.getLogger(getClass()).debug("peer {} unavailable",entry.getKey(),e);
            } catch (InterruptedException e) {
                entry.getValue().cancel(true);
                Thread.currentThread().interrupt();
            }
        }
        return replies;
    }

    static final List<Integer> ALL = List.of(0,1,2,3,4,5);
    private Map<Integer,String> query(String op,String b,String k,int required) {
        if (!op.equals("buckets")) BucketName.validate(b);
        var replies = parallel(ALL,i -> peers[i].text(new Call(op,b,k)));
        if (replies.size()<required) throw unavailable();
        if (!op.equals("drop")) {
            replies.values().removeIf("absent"::equals);
            if (replies.isEmpty()) throw new StorageException(NO_SUCH_BUCKET,"Bucket missing");
            if (replies.size()<required) throw unavailable();
        }
        return replies;
    }

    @Override public void createBucket(String b) {
        if (query("create",b,"",W).values().stream().allMatch("exists"::equals))
            throw new StorageException(BUCKET_EXISTS,"Bucket already exists");
    }
    @Override public void deleteBucket(String b) throws IOException {
        if (!listObjects(b,"").isEmpty() || query("drop",b,"",W).containsValue("busy"))
            throw new StorageException(BUCKET_NOT_EMPTY,"Bucket not empty");
    }
    @Override public List<BucketInfo> listBuckets() {
        var found = new TreeMap<String,BucketInfo>();
        var votes = new HashMap<String,Integer>();
        for (var text : query("buckets","","",R).values()) text.lines().forEach(line -> {
            var fields = line.split(" ");
            votes.merge(fields[0],1,Integer::sum);
            found.putIfAbsent(fields[0],new BucketInfo(fields[0],Instant.parse(fields[1])));
        });
        return found.values().stream().filter(b -> votes.get(b.name())>=R).toList();
    }

    private Map<ObjectMeta,List<Integer>> groups(String b,Map<Integer,String> replies) throws IOException {
        var groups = new HashMap<ObjectMeta,List<Integer>>();
        for (var entry : replies.entrySet()) {
            int node = entry.getKey();
            for (String line : entry.getValue().split("\n")) {
                if (line.isEmpty()) continue;
                var m = unpack(line.split("[.]",2)[0]);
                if (m.shardIndex()==position(b,m.key(),node) && m.nodeOrder().equals(order(b,m.key())))
                    groups.computeIfAbsent(m.withShardIndex(0),ignore -> new ArrayList<>()).add(node);
            }
        }
        return groups;
    }

    @Override public List<ObjectMeta> listObjects(String b,String prefix) throws IOException {
        var found = new TreeMap<String,ObjectMeta>(LocalStore::compareUtf8);
        groups(b,query("list",b,prefix,R)).forEach((m,nodes) -> {
            if (nodes.size()>=R && !m.tombstone() && (prefix.startsWith("\0") || !m.key().startsWith("\0"))) found.put(m.key(),m);
        });
        return List.copyOf(found.values());
    }

    record Selection(ObjectMeta meta,List<Integer> nodes,Map<Integer,String> replies) {}
    private Selection select(String b,String k,boolean peek) throws IOException {
        ObjectKey.validate(k);
        var replies = query(peek?"peek":"label",b,k,R);
        var groups = groups(b,replies);
        for (var e : groups.entrySet()) {
            var m = e.getKey();
            if (e.getValue().size()>=R && m.key().equals(k)) {
                if (m.tombstone()) throw missing();
                return new Selection(m,e.getValue(),replies);
            }
        }
        // During collection the six matching tombstones become six empty labels
        // independently. Only count explicit absence or a validated deletion.
        long absent = replies.values().stream().filter(String::isEmpty).count();
        long deleted = groups.entrySet().stream()
                .filter(e -> e.getKey().key().equals(k) && e.getKey().tombstone())
                .mapToLong(e -> e.getValue().size()).sum();
        if (absent+deleted==replies.size()) throw missing();
        throw unavailable();
    }

    static StorageException missing() { return new StorageException(NO_SUCH_KEY,"Key missing"); }
    @Override public ObjectMeta head(String b,String k) throws IOException { return select(b,k,false).meta(); }

    private String version(Map<Integer,String> labels) throws IOException {
        long now = System.currentTimeMillis();
        for (String encoded : labels.values()) if (!encoded.isEmpty())
            now = Math.max(now,Long.parseLong(unpack(encoded).dataFile().substring(5,18))+1);
        long min = now;
        return "data-"+clock.updateAndGet(prev -> Math.max(min,prev+1))+"-"+UUID.randomUUID();
    }

    @Override public void delete(String b,String k) throws IOException {
        ObjectKey.validate(k);
        var labels = query("label",b,k,W);
        var m = new ObjectMeta(k,0,"","",Instant.now(),version(labels),0,4,2,1<<20,true,order(b,k),"",Map.of());
        if (publish(b,m,UUID.randomUUID().toString(),labels.keySet()).size()<W) throw unavailable();
    }

    private Set<Integer> publish(String b,ObjectMeta m,String id,Collection<Integer> nodes) {
        var committed = parallel(nodes,i -> {
            var w = new StringWriter();
            m.withShardIndex(position(b,m.key(),i)).writeTo(w);
            var bytes = new ByteArrayInputStream(w.toString().getBytes(StandardCharsets.UTF_8));
            try (var result = peers[i].call(new Call("commit",b,m.key(),id,0,0),bytes)) {
                String ack = new String(result.readAllBytes(),StandardCharsets.UTF_8);
                return switch (ack) {
                    case "ok" -> Boolean.FALSE;
                    case "replaced" -> Boolean.TRUE;
                    default -> null;
                };
            }
        });
        // A single-target publication is a repair of an already readable version.
        boolean readable = nodes.size()==1 || committed.size()>=R;
        var replaced = committed.keySet().stream().filter(committed::get).toList();
        parallel(replaced,i -> peers[i].text(new Call(readable ? "settle" : "rollback",b,m.key(),m.dataFile(),0,0)));
        return committed.keySet();
    }

    @Override public ObjectMeta put(String b,String k,String type,InputStream body) throws IOException {
        return put(b,k,type,body,Map.of(),null,"");
    }

    public ObjectMeta put(String b,String k,String type,InputStream body,Map<String,String> headers,String etag,String parts) throws IOException {
        ObjectKey.validate(k);
        if (live()<W) throw unavailable();
        var labels = query("label",b,k,W);
        String version = version(labels);
        return stream(b,k,body,labels.keySet(),W,(size,hash) ->
                new ObjectMeta(k,size,etag==null?hash:etag,type,Instant.now(),version,0,4,2,1<<20,
                        false,order(b,k),parts,Map.copyOf(headers)));
    }

    /** A single producer per pipe, bounded to one block per peer. */
    private final class Upload {
        final PipedInputStream in = new PipedInputStream(262148);
        final DataOutputStream out;
        final Future<Boolean> ack;
        Upload(int i,Call call) throws IOException {
            out = new DataOutputStream(new BufferedOutputStream(new PipedOutputStream(in),32768));
            ack = pool.submit(() -> {
                try (in; var result = peers[i].call(call,in)) {
                    return Arrays.equals(result.readAllBytes(),new byte[]{'o','k'});
                }
            });
        }
        void close() {
            try { out.close(); }
            catch (IOException e) { ack.cancel(true); }
        }
    }

    private static final int SMALL_PUT_LIMIT = 16384;

    private ObjectMeta stream(String b,String k,InputStream source,Collection<Integer> targets,int required,
                              java.util.function.BiFunction<Long,String,ObjectMeta> label) throws IOException {
        String id = UUID.randomUUID().toString();
        var uploads = new HashMap<Integer,Upload>();
        Set<Integer> committed = Set.of();
        try {
            var md = MessageDigest.getInstance("MD5");
            byte[] probe = new byte[SMALL_PUT_LIMIT + 1];
            int probeLen = source.readNBytes(probe, 0, probe.length);
            if (probeLen <= SMALL_PUT_LIMIT) {
                md.update(probe, 0, probeLen);
                byte[][] payloads = new byte[6][];
                if (probeLen == 0) {
                    Arrays.fill(payloads, new byte[0]);
                } else {
                    int shardLen = ErasureCodec.STANDARD.shardLength(probeLen);
                    byte[][] shards = ErasureCodec.STANDARD.newShardBuffers(probeLen);
                    ErasureCodec.STANDARD.encode(probe, probeLen, shards);
                    CRC32C crc = new CRC32C();
                    for (int s = 0; s < 6; s++) {
                        crc.reset();
                        crc.update(shards[s], 0, shardLen);
                        int sum = (int) crc.getValue();
                        byte[] piece = new byte[4 + shardLen];
                        piece[0] = (byte) (sum >>> 24);
                        piece[1] = (byte) (sum >>> 16);
                        piece[2] = (byte) (sum >>> 8);
                        piece[3] = (byte) sum;
                        System.arraycopy(shards[s], 0, piece, 4, shardLen);
                        payloads[s] = piece;
                    }
                }
                var prepared = parallel(targets, i -> {
                    try (var result = peers[i].call(new Call("prepare",b,k,id,0,0),
                            new ByteArrayInputStream(payloads[position(b,k,i)]))) {
                        return Arrays.equals(result.readAllBytes(), new byte[]{'o','k'}) ? true : null;
                    }
                });
                if (prepared.size() < required) throw unavailable();
                var m = label.apply((long) probeLen, HexFormat.of().formatHex(md.digest()));
                committed = publish(b, m, id, prepared.keySet());
                if (committed.size() < required) throw unavailable();
                return m;
            }
            InputStream full = new SequenceInputStream(new ByteArrayInputStream(probe, 0, probeLen), source);
            for (int i : targets) uploads.put(i,new Upload(i,new Call("prepare",b,k,id,0,0)));
            CRC32C crc = new CRC32C();
            long size = ErasureCodec.STANDARD.encodeStream(new DigestInputStream(full,md),(block,shards,len) -> {
                var iter = uploads.entrySet().iterator();
                while (iter.hasNext()) {
                    var e = iter.next();
                    var piece = shards[position(b,k,e.getKey())];
                    crc.reset();
                    crc.update(piece,0,len);
                    try {
                        e.getValue().out.writeInt((int)crc.getValue());
                        e.getValue().out.write(piece,0,len);
                    } catch (IOException failed) {
                        e.getValue().close();
                        iter.remove();
                    }
                }
                if (uploads.size()<required) throw unavailable();
            });
            uploads.values().forEach(Upload::close);
            var prepared = parallel(uploads.keySet(),i -> uploads.get(i).ack.get() ? true : null);
            if (prepared.size()<required) throw unavailable();
            var m = label.apply(size,HexFormat.of().formatHex(md.digest()));
            committed = publish(b,m,id,prepared.keySet());
            if (committed.size()<required) throw unavailable();
            return m;
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        } finally {
            uploads.values().forEach(Upload::close);
            var cleanup = new ArrayList<>(targets);
            cleanup.removeAll(committed);
            if (!cleanup.isEmpty()) parallel(cleanup,i -> {
                if (uploads.containsKey(i)) {
                    try { uploads.get(i).ack.get(3,TimeUnit.SECONDS); }
                    catch (ExecutionException | CancellationException failed) { /* abort below */ }
                }
                return peers[i].text(new Call("abort",b,k,id,0,0));
            });
        }
    }

    @Override public StoredObject get(String b,String k) throws IOException {
        return get(b,k,0,Long.MAX_VALUE,false);
    }

    public StoredObject range(String b,String k,String range) throws IOException {
        var selected = select(b,k,true);
        var slice = dev.stash.api.actions.ByteRange.parse(range,selected.meta().size());
        return new StoredObject(selected.meta(),new ShardInput(this,b,selected,slice.first(),slice.last(),false));
    }

    public StoredObject get(String b,String k,long start,long end,boolean scrub) throws IOException {
        var selected = select(b,k,true);
        var body = new ShardInput(this,b,selected,start,end,scrub);
        return new StoredObject(selected.meta(),body);
    }

    InputStream open(int node,String b,Selection selected,long offset,long length) throws IOException {
        var inline = selected.replies().get(node).split("[.]",2);
        if (inline.length==2) return new ByteArrayInputStream(Base64.getDecoder().decode(inline[1]));
        var m = selected.meta();
        return peers[node].read(new Call("read",b,m.key(),m.dataFile(),offset,length));
    }

    record Repair(String bucket,ObjectMeta meta,int node) {}
    void enqueue(String b,ObjectMeta m,int i) {
        var job = new Repair(b,m,i);
        if (peers[i].up() && queued.add(job) && !repairs.offer(job)) queued.remove(job);
    }

    private void repairLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                var job = repairs.take();
                try {
                    var m = job.meta();
                    var targets = List.of(job.node());
                    if (m.tombstone()) {
                        if (publish(job.bucket(),m,UUID.randomUUID().toString(),targets).isEmpty()) continue;
                    } else {
                        var current = get(job.bucket(),m.key());
                        try (var in = current.body()) {
                            if (!m.equals(current.meta())) continue;
                            stream(job.bucket(),m.key(),in,targets,1,(size,hash) -> m);
                        }
                    }
                    healed.increment();
                } finally {
                    queued.remove(job);
                }
            } catch (InterruptedException stop) {
                return;
            } catch (Exception e) {
                LoggerFactory.getLogger(getClass()).debug("repair deferred",e);
            }
        }
    }

    private void scanLoop() {
        long lastScrubNanos = 0;
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(3000);
                int leader = ALL.stream().filter(i -> peers[i].up()).findFirst().orElse(self);
                long scrubDelay = Long.getLong("stash.scrubDelayMillis",2);
                long scrubIntervalNanos = TimeUnit.MILLISECONDS.toNanos(
                        Long.getLong("stash.scrubIntervalMillis", scrubDelay == 0 ? 0L : 30_000L));
                long now = System.nanoTime();
                boolean doScrub = lastScrubNanos == 0 || (now - lastScrubNanos) >= scrubIntervalNanos;
                byte[] buffer = doScrub ? new byte[262144] : null;
                for (var bucket : listBuckets()) {
                    var b = bucket.name();
                    if (!local.disk.hasBucket(b)) local.disk.createBucket(b);
                    if (leader==self) {
                        var groups = groups(b,query("list",b,"",R));
                        for (var entry : groups.entrySet()) {
                            var candidate = entry.getKey();
                            if (candidate.tombstone() && entry.getValue().size()==ALL.size()
                                    && candidate.lastModified().isBefore(Instant.now().minus(Duration.ofDays(1)))) {
                                parallel(ALL,i -> peers[i].text(new Call("purge",b,candidate.key(),
                                        candidate.dataFile(),0,0)));
                                continue;
                            }
                            if (entry.getValue().size()<R) continue;
                            for (int i : ALL) if (!entry.getValue().contains(i)) enqueue(b,entry.getKey(),i);
                        }
                    }
                    if (!doScrub) continue;
                    for (var m : local.disk.listObjects(b,"")) {
                        if (m.tombstone()) continue;
                        if (scrubDelay > 0) Thread.sleep(scrubDelay);
                        try {
                            var data = local.disk.open(b,m.key());
                            if (data==null) continue;
                            try (var in = new DataInputStream(java.nio.channels.Channels.newInputStream(data.channel()))) {
                                if (!m.equals(data.meta())) continue;
                                var crc = new CRC32C();
                                for (long left=m.size(); left>0; left-=m.blockSize()) {
                                    int n = (int)((Math.min(left,m.blockSize())+3)/4);
                                    if (buffer.length<n) buffer = new byte[n];
                                    int expected = in.readInt();
                                    in.readFully(buffer,0,n);
                                    crc.reset();
                                    crc.update(buffer,0,n);
                                    if (expected!=(int)crc.getValue()) {
                                        rot.increment();
                                        enqueue(b,m.withShardIndex(0),self);
                                        break;
                                    }
                                }
                            }
                        } catch (IOException e) {
                            enqueue(b,m.withShardIndex(0),self);
                        }
                    }
                }
                if (doScrub) lastScrubNanos = System.nanoTime();
            } catch (InterruptedException stop) {
                return;
            } catch (Exception e) {
                LoggerFactory.getLogger(getClass()).debug("scan deferred",e);
            }
        }
    }
}
