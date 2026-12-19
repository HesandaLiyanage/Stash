"""Capacity, recovery and pre-body refusal measurements on disposable Stash volumes."""
from bench import *
import hashlib, json

assert project=="measurestash"
MIB=1<<20

def upload(key):
    run("aws","s3api","put-object","--bucket",bucket,"--key",key,"--body","target/disk-payload")

def load(size,number):
    src=Path("target/disk-payload")
    src.parent.mkdir(exist_ok=True)
    src.write_bytes(os.urandom(size))
    digest=hashlib.file_digest(src.open("rb"),"sha256").hexdigest()
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        list(pool.map(upload,("key"+str(i) for i in range(number))))
    print("payload",size,"count",number,"sha256",digest)
    return digest

def disk(node,cmd):
    return run(*compose,"exec","-T","stash-"+node,"sh","-ec",cmd,capture=True).strip()

def overhead(size,number):
    reset()
    load(size,number)
    amounts=[int(disk(n,"du -sk /data/"+bucket).split()[0])*1024 for n in nodes]
    print(json.dumps(dict(size=size,count=number,allocated=amounts,ratio=sum(amounts)/(size*number))),flush=True)

def refusal():
    reset()
    degrade(2)
    Path("target/disk-payload").write_bytes(os.urandom(MIB))
    key="must-not-exist"
    # Send headers only, wait for the very first HTTP status, and never upload a body.
    import datetime, hmac, socket
    path="/"+bucket+"/"+key
    stamp=datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    scope=stamp[:8]+"/us-east-1/s3/aws4_request"
    names="host;x-amz-content-sha256;x-amz-date"
    canonical="\n".join(["PUT",path,"","host:localhost:9000\nx-amz-content-sha256:UNSIGNED-PAYLOAD\nx-amz-date:"+stamp+"\n",names,"UNSIGNED-PAYLOAD"])
    secret=("AWS4"+os.environ["AWS_SECRET_ACCESS_KEY"]).encode()
    for part in scope.split("/"): secret=hmac.digest(secret,part.encode(),"sha256")
    signature=hmac.digest(secret,("\n".join(["AWS4-HMAC-SHA256",stamp,scope,hashlib.sha256(canonical.encode()).hexdigest()])).encode(),"sha256").hex()
    auth="AWS4-HMAC-SHA256 Credential="+os.environ["AWS_ACCESS_KEY_ID"]+"/"+scope+", SignedHeaders="+names+", Signature="+signature
    with socket.create_connection(("localhost",9000),timeout=6) as sock:
        req=f"PUT {path} HTTP/1.1\r\nHost: localhost:9000\r\nExpect: 100-continue\r\nContent-Length: 1048576\r\nx-amz-date: {stamp}\r\nx-amz-content-sha256: UNSIGNED-PAYLOAD\r\nAuthorization: {auth}\r\nConnection: close\r\n\r\n"
        sock.sendall(req.encode())
        first=sock.recv(8192)
        print(first)
        assert first.startswith(b"HTTP/1.1 503")
    run(*compose,"start","stash-e","stash-f")
    wait(0)
    for n in nodes:
        path="/data/"+bucket+"/"+hashlib.sha256(key.encode()).hexdigest()
        assert disk(n,"test ! -e "+path+" && echo absent")=="absent"
        print(n,"absent")

def heal(total):
    reset()
    run("bash","scripts/host.sh")
    run("df","-h",".")
    if shutil.disk_usage(".").free < total*1.5+3000000000:
        raise RuntimeError(f"Need {total*1.5+3000000000} bytes. Available: {shutil.disk_usage('.').free}")
    size=62500000 if total==10**10 else 64*MIB
    n=total//size
    digest=load(size,n)
    hashes=disk("f",f"find /data/{bucket} -name 'data-*' -exec sha256sum {{}} + | sort")
    assert len(hashes.splitlines())==n
    run(*compose,"stop","stash-f")
    run(*compose,"rm","-f","stash-f")
    run("docker","volume","rm","measurestash_data-f")
    start=time.monotonic()
    run(*compose,"up","-d","--no-deps","stash-f")
    deadline=start+900
    while time.monotonic()<deadline:
        time.sleep(1)
        found=disk("f",f"find /data/{bucket} -name 'data-*' 2>/dev/null | wc -l")
        if int(found)==n: break
    actual=disk("f",f"find /data/{bucket} -name 'data-*' -exec sha256sum {{}} + | sort")
    assert hashes==actual
    elapsed=time.monotonic()-start
    print("Verified identical SHA-256 inventory",hashlib.sha256(actual.encode()).hexdigest(),flush=True)
    print(json.dumps(dict(bytes=total,sha256=digest,shard_files=n,verified=True,seconds=elapsed,MBps=total/1e6/elapsed)),flush=True)

def catchup():
    reset()
    degrade(1)
    start=time.monotonic()
    digest=load(4096,100)
    time.sleep(max(0,60-(time.monotonic()-start)))
    restart=time.monotonic()
    run(*compose,"start","stash-f")
    while time.monotonic()-restart<300:
        if int(disk("f","find /data/"+bucket+" -name meta | wc -l"))==100: break
        time.sleep(.5)
    else: raise TimeoutError()
    end=time.monotonic()
    print(json.dumps(dict(offline=restart-start,objects=100,payload=digest,labels_restored=end-restart)),flush=True)

for job in sys.argv[2:]:
    for trial in range(1,4):
        print("trial",trial,job,flush=True)
        if job=="refusal": refusal()
        elif job=="overhead":
            overhead(64*MIB,8)
            overhead(4096,64)
        elif job=="heal": heal(10**10)
        elif job=="heal-small": heal(1<<30)
        elif job=="catchup": catchup()
        else: raise ValueError(job)
run(*compose,"down","-v","-t","2")
