"""Use only on disposable measure{engine} Compose projects. Requires scripts/bench-env.sh."""
import os, pathlib, time, shutil, subprocess, sys, urllib.request, concurrent.futures, signal, shlex
from pathlib import Path

engine = sys.argv[1]
assert engine in ("stash","minio","plain")
project = "measure"+engine
assert os.environ["COMPOSE_PROJECT_NAME"]==project
bucket = "bench-"+engine
raw = Path("results/raw/bench")
raw.mkdir(exist_ok=True,parents=True)
compose = ["docker","compose","-p",project]
nodes = "a" if engine=="plain" else "abcdef"

def run(*args,capture=False,check=True):
    print("+",shlex.join(args),flush=True)
    proc = subprocess.run(args,stdout=subprocess.PIPE if capture else None,check=check,text=True)
    return proc.stdout if capture else proc.returncode

def reset():
    run(*compose,"down","-v","-t","2")
    run(*compose,"up","-d","--no-build" if os.getenv("MEASURE_PREBUILT") else "--build")
    wait(0)
    if engine=="stash": run("bash","scripts/host.sh")
    deadline=time.monotonic()+45
    while True:
        if run("aws","s3","ls",check=False)==0: break
        if time.monotonic()>=deadline: raise TimeoutError("s3 endpoint readiness")
        time.sleep(1)
    run("aws","s3","mb","s3://"+bucket)

def wait(down):
    deadline=time.monotonic()+100
    last=""
    while time.monotonic()<deadline:
        try:
            page=urllib.request.urlopen("http://localhost:8404/;csv",timeout=2).read().decode()
            rows=[r.split(",") for r in page.splitlines() if r.startswith("stash,") and r.split(",")[1] in nodes]
            if len(rows)!=len(nodes): raise ValueError(f"missing servers: {len(rows)}")
            up=sum(r[17]=="UP" for r in rows)
            offline=sum(r[17]=="DOWN" or r[17].startswith("MAINT") for r in rows)
            if offline!=down or up!=len(nodes)-down:
                raise ValueError(f"health checks pending: up={up} offline={offline} states={[r[17] for r in rows]}")
            if engine=="stash":
                info=urllib.request.urlopen("http://localhost:9000/metrics",timeout=2).read().decode()
                if f"stash_live_nodes {6-down}\n" not in info:
                    raise ValueError(f"probe pending: {info.strip()}")
                print(info)
            print("\n".join(",".join(r) for r in rows),flush=True)
            return
        except (OSError,ValueError) as e:
            last=str(e)
            time.sleep(1)
    print("last wait error:",last,flush=True)
    run(*compose,"ps","-a",check=False)
    raise TimeoutError("health convergence")

def preload(size,n):
    src=Path("target/bench-payload")
    src.write_bytes(os.urandom(size))
    def send(i):
        run("aws","s3api","put-object","--bucket",bucket,"--key","data"+str(i),"--body",str(src))
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        list(pool.map(send,range(n)))

def degrade(n):
    if n:
        run(*compose,"stop","-t","3",*["stash-"+ch for ch in "fe"[:n]])
        wait(n)

def benchmark(label,trial,op,size,threads,duration,extra):
    tag=f"{engine}-{label}-{trial}"
    dest=raw/tag
    cmd=["target/warp",op,"--host","127.0.0.1:9000","--region","us-east-1","--lookup","path",
         "--bucket",bucket,"--obj.size",size,"--concurrent",str(threads),"--duration",duration,
         "--disable-multipart","--no-color","--noclear","--benchdata",str(dest),*extra]
    services=run(*compose,"ps","-q",capture=True).split()
    print("+",shlex.join(cmd),flush=True)
    print("free at start",shutil.disk_usage(".").free,flush=True)
    t=time.monotonic()
    snapshot=None
    with open(str(dest)+".log","x") as log,open(str(dest)+".stats","x") as stats:
        proc=subprocess.Popen(cmd,stdout=log,stderr=subprocess.STDOUT)
        while proc.poll() is None:
            elapsed=time.monotonic()-t
            if elapsed>(6 if label=="probe" else 18) and snapshot is None:
                snapshot=subprocess.Popen(["docker","stats","--no-stream","--format",
                    "{{.Name}} {{.CPUPerc}} {{.MemUsage}}",*services],stdout=stats,stderr=subprocess.STDOUT)
            free=shutil.disk_usage(".").free
            if free<3500000000 or elapsed>260:
                print("STOP safety guard",tag,free,elapsed,flush=True)
                proc.terminate()
                try: proc.wait(timeout=4)
                except subprocess.TimeoutExpired: proc.kill()
                break
            time.sleep(.3)
        print("exit",tag,proc.wait(),"elapsed",time.monotonic()-t,flush=True)
        if snapshot: snapshot.wait()
    print(Path(str(dest)+".log").read_text()[-1200:],flush=True)
    if proc.returncode: raise RuntimeError("warp failed "+tag)

def measure(job):
    if job=="get":
        reset()
        preload(64<<20,16)
        for n in (0,1,2):
            if n:
                run(*compose,"stop","-t","3","stash-"+"fe"[n-1])
                wait(n)
            for trial in range(1,4):
                benchmark("read"+str(n),trial,"get","64MiB",16,"2m",["--list-existing","--objects","16"])
    elif job=="small":
        reset()
        preload(4096,64)
        for trial in range(1,4):
            benchmark("smallget",trial,"get","4KiB",32,"30s",["--list-existing","--objects","64"])
    elif job=="probe":
        reset()
        benchmark("probe",1,"put","4KiB",2,"8s",[])
        benchmark("probe",2,"get","4KiB",2,"8s",["--list-existing","--objects","32"])
    elif job in ("put","put1","smallput","mixed"):
        for trial in range(1,4):
            reset()
            if job=="put1": degrade(1)
            if job=="mixed":
                benchmark(job,trial,"mixed","1MiB",20,"30s",["--objects","200"])
            elif job=="smallput":
                benchmark(job,trial,"put","4KiB",32,"30s",[])
            else:
                benchmark(job,trial,"put","64MiB",16,"2m",[])
    else: raise ValueError(job)

if __name__=="__main__":
    run("date","-u")
    run("git","rev-parse","HEAD")
    run("go","version","-m","target/warp")
    for job in sys.argv[2:]:
        measure(job)
    run(*compose,"down","-v","-t","2")
