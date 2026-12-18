"""Seeded destructive faults restricted to the disposable stashfault Compose project."""
import base64, collections, concurrent.futures as futures, datetime, hashlib, hmac, http.client
import json, os, random, subprocess, sys, threading, time, xml.etree.ElementTree as ET

seed = int(sys.argv[1])
count = int(sys.argv[2]) if len(sys.argv)>2 else 10000
rng = random.Random(seed)
start = time.monotonic()
prefix = f"fault-{seed}-"
nodes = "abcdef"
errors = collections.Counter()
ack, deleted, wrong = {}, set(), []
lock = threading.Lock()
done = threading.Event()
local = threading.local()
sha = lambda b: hashlib.sha256(b).hexdigest()
assert os.environ["COMPOSE_PROJECT_NAME"] == "stashfault"

def event(name, **values):
    with lock:
        print(json.dumps(dict(t=time.monotonic()-start,event=name,**values)),flush=True)

def name(i):
    return "stashfault-stash-"+i+"-1"

def docker(*args, stdin=None):
    return subprocess.run(["docker",*args],input=stdin,text=True,capture_output=True,check=True,timeout=90).stdout

def shell(node, command, data=None):
    return docker("exec","-i",name(node),"bash","-ec",command,stdin=data)

def request(method,path,data=b"",query=""):
    date = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    digest = sha(data)
    scope = date[:8]+"/us-east-1/s3/aws4_request"
    signed = "host;x-amz-content-sha256;x-amz-date"
    canonical = "\n".join([method,path,query,"host:localhost:9000\nx-amz-content-sha256:"+digest+
                           "\nx-amz-date:"+date+"\n",signed,digest])
    key = ("AWS4"+os.environ["AWS_SECRET_ACCESS_KEY"]).encode()
    for part in scope.split("/"):
        key = hmac.digest(key,part.encode(),"sha256")
    sig = hmac.digest(key,("\n".join(["AWS4-HMAC-SHA256",date,scope,sha(canonical.encode())])).encode(),"sha256").hex()
    auth = "AWS4-HMAC-SHA256 Credential="+os.environ["AWS_ACCESS_KEY_ID"]+"/"+scope+", SignedHeaders="+signed+", Signature="+sig
    if not hasattr(local,"conn"):
        local.conn = http.client.HTTPConnection("localhost",9000,timeout=25)
    try:
        local.conn.request(method,path+("?"+query if query else ""),data,{"Authorization":auth,"x-amz-date":date,"x-amz-content-sha256":digest})
        resp = local.conn.getresponse()
        body = resp.read()
        status = resp.status
        etag = resp.getheader("ETag")
    except (OSError,http.client.HTTPException) as e:
        local.conn.close()
        status,body,etag = type(e).__name__,b"",None
    if status not in (200,204) and not (status==404 and path in deleted):
        with lock:
            errors[method+" "+str(status)] += 1
    return status,body,etag

def upload(path,data):
    if len(data)<16<<20:
        return request("PUT",path,data)[0]
    code,body,_ = request("POST",path,query="uploads=")
    if code!=200: return code
    uid = ET.fromstring(body).find("{*}UploadId").text
    parts = []
    for n in (1,2):
        block = data[(n-1)*8388608:n*8388608]
        event("part",key=path,n=n,sha256=sha(block))
        code,_,tag = request("PUT",path,block,f"partNumber={n}&uploadId={uid}")
        if code!=200: return code
        parts.append(f"<Part><PartNumber>{n}</PartNumber><ETag>{tag}</ETag></Part>")
    return request("POST",path,("<CompleteMultipartUpload>"+"".join(parts)+"</CompleteMultipartUpload>").encode(),"uploadId="+uid)[0]

def put(i,version=0):
    path = f"/{prefix}{i%25:02d}/k{i}"
    size = 16777216 if i%5000==0 else 8388608 if i%2000==0 else 1048577 if i%250==0 else 1048576 if i%200==0 else 65536 if i%10==0 else 1024
    data = random.Random(seed*100000+i+version*100000000).randbytes(size)
    expected = sha(data)
    for attempt in range(120):
        status = upload(path,data)
        event("put",key=path,size=size,sha256=expected,status=status)
        if status==200:
            with lock: ack[path]=expected
            return
        time.sleep(.25)
    raise RuntimeError("unacknowledged "+path)

def read(path,expected):
    status,body,_ = request("GET",path)
    if status==200 and sha(body)!=expected:
        wrong.append(path)
        event("mismatch",key=path,expected=expected,actual=sha(body))
    return status

def reader(index):
    r = random.Random(seed+index)
    while not done.is_set():
        with lock:
            path = r.choice(list(ack)) if ack else None
            expected = ack.get(path)
        if path: read(path,expected)
        time.sleep(.03)

def wait_for(predicate,timeout=300):
    until=time.monotonic()+timeout
    while not predicate():
        if time.monotonic()>until: raise TimeoutError("condition did not converge")
        time.sleep(.25)

def metrics():
    result = collections.Counter()
    for i in nodes:
        out = shell(i,"exec 3<>/dev/tcp/localhost/9000; printf 'GET /metrics HTTP/1.0\r\nHost: localhost\r\n\r\n' >&3; cat <&3")
        for row in out.splitlines():
            if row.startswith("stash_"):
                k,v = row.split()
                result[k]+=int(v)
    event("metrics",counters=result)
    return result

def files(node):
    return shell(node,f"find /data/{prefix}* -type f -name 'data-*' -printf '%p %s\\n'").splitlines()

def flip():
    inventory = [(i,*line.split()) for i in nodes for line in sorted(files(i))]
    chosen = rng.sample(inventory,len(inventory)//100)
    event("sample",files=len(inventory),flips=len(chosen))
    saved = {}
    for node in nodes:
        batch = []
        for i,path,size in chosen:
            if i!=node: continue
            assert path.startswith("/data/"+prefix)
            batch.append(path+" "+str(rng.randrange(int(size))))
        if not batch: continue
        out = shell(node,r"""
while read -r f off; do
    sha256sum "$f"
    value=$(od -An -tu1 -j "$off" -N1 "$f")
    printf "\\$(printf '%03o' "$((value ^ 1))")" | dd of="$f" bs=1 seek="$off" count=1 conv=notrunc status=none
done
""","\n".join(batch)+"\n")
        saved[node] = out
        event("flips",node=node,offsets=batch,original=out)
    def restored():
        for i,checks in saved.items():
            if shell(i,"sha256sum --quiet -c - || echo pending",checks): return False
        return True
    wait_for(restored,600)
    event("all_flips_restored",count=len(chosen))

def faults():
    a,b,c,d = rng.sample("abcde",4)
    wait_for(lambda:len(ack)>=count//20)
    time.sleep(rng.uniform(.1,.8))
    # Observe an open staging file before delivering SIGKILL.
    probe = f"for x in {{1..500}}; do f=$(find /data/{prefix}* -name 'prepare-*' -print -quit); if test -n \"$f\"; then echo \"$f\"; exit; fi; sleep .01; done; exit 1"
    active = shell(a,probe).strip()
    docker("kill","-s","KILL",name(a))
    event("kill",node=a,observed_prepare=active)
    time.sleep(rng.uniform(3,5))
    docker("kill",name(b))
    event("kill",node=b)
    time.sleep(5)
    for i in (a,b):
        docker("start",name(i))
        event("start",node=i)
    time.sleep(8)
    wait_for(lambda:len(ack)>=count//3)
    docker("pause",name(c))
    event("pause",node=c)
    try: time.sleep(rng.uniform(5,8))
    finally: docker("unpause",name(c))
    event("unpause",node=c)
    time.sleep(6)
    wait_for(lambda:len(ack)>=count//2)
    # Never fill a persistent Docker volume or the host.
    assert shell("f","stat -f -c %T /data").strip()=="tmpfs"
    try:
        out = shell("f","test $(stat -f -c %T /data) = tmpfs; dd if=/dev/zero of=/data/.fault-fill bs=1M count=400 2>&1 || true; df -k /data")
        if "No space left" not in out: raise RuntimeError(out)
        before=len(ack)
        event("full",df=out)
        time.sleep(6)
        event("full_writes",count=len(ack)-before)
    finally:
        shell("f","rm -f /data/.fault-fill")
    event("space_freed")

def main():
    event("start_run",seed=seed,objects=count)
    for i in nodes:
        assert docker("inspect","-f",'{{index .Config.Labels "com.docker.compose.project"}}',name(i)).strip()=="stashfault"
    if len(sys.argv)>3:
        with open(sys.argv[3]) as log:
            for line in log:
                if not line.startswith("{"): continue
                row=json.loads(line)
                if row["event"]=="metrics": initial=collections.Counter(row["counters"])
                if row["event"]=="put":
                    if row["status"]==200: ack[row["key"]]=row["sha256"]
                    else: errors["PUT "+str(row["status"])]+=1
                if row["event"]=="mismatch": wrong.append(row["key"])
        assert len(ack)==count
        with futures.ThreadPoolExecutor(16) as pool:
            return verify(pool,initial)
    initial = metrics()
    for b in range(25):
        assert request("PUT",f"/{prefix}{b:02d}")[0]==200
    with futures.ThreadPoolExecutor(16) as pool:
        workers = [pool.submit(reader,i) for i in range(3)]
        fault = pool.submit(faults)
        try:
            list(pool.map(put,range(count)))
            fault.result()
            event("load_done",ack=len(ack))
            flip()
        finally:
            done.set()
        for w in workers: w.result()
        list(pool.map(lambda i:put(i,1),range(1,count,101)))
        verify(pool,initial)

def verify(pool,initial):
    for i in range(2,count,137):
        path=f"/{prefix}{i%25:02d}/k{i}"
        for attempt in range(5):
            status=request("DELETE",path)[0]
            if status==204: break
            event("delete_retry",key=path,status=status)
            time.sleep(1)
        else: raise RuntimeError("delete failed "+path)
        deleted.add(path)
        event("delete",key=path,sha256=ack.pop(path))
    def check(item):
        k,digest=item
        for attempt in range(3):
            status=read(k,digest)
            if status==200: break
            event("verify_retry",key=k,status=status)
            time.sleep(1)
        event("verify",key=k,status=status)
        return status!=200
    lost=sum(pool.map(check,ack.items()))
    resurrected=0
    for k in sorted(deleted):
        for attempt in range(3):
            status=request("GET",k)[0]
            if status in (200,404): break
            event("delete_check_retry",key=k,status=status)
            time.sleep(1)
        event("verify_delete",key=k,status=status)
        resurrected+=status!=404
    final=metrics()
    event("summary",seed=seed,ack=len(ack)+len(deleted),live=len(ack),deleted=len(deleted),lost=lost,
          wrong=len(wrong),delete_failures=resurrected,errors=errors,metrics_delta=final-initial)
    if lost or wrong or resurrected: raise SystemExit(1)

if __name__=="__main__":
    try: main()
    except subprocess.CalledProcessError as exc:
        print(exc.stderr,file=sys.stderr)
        raise
