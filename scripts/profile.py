"""Collect an independent CPU profile during a large GET pass."""
from bench import *
import collections
import json
import datetime

assert project=="measurestash" and os.environ["STASH_OVERRIDE"]=="deploy/profile.yml"
reset()
preload(64<<20,16)
begin = time.time()
benchmark("profile",1,"get","64MiB",16,"30s",["--list-existing","--objects","16"])
end = time.time()
run(*compose,"stop","-t","15","stash-a")
run(*compose,"cp","stash-a:/tmp/stash.jfr","target/stash.jfr")
run(*compose,"down","-v")
run(os.environ["JAVA_HOME"]+"/bin/jfr","summary","target/stash.jfr")
events=json.loads(run(os.environ["JAVA_HOME"]+"/bin/jfr","print","--json","--events","jdk.ExecutionSample","--stack-depth","64","target/stash.jfr",capture=True))
tops=collections.Counter()
stash=collections.Counter()
for e in events["recording"]["events"]:
    values=e["values"]
    stamp=datetime.datetime.fromisoformat(values["startTime"]).timestamp()
    if not (begin<=stamp<=end) or not values["stackTrace"]: continue
    frames=[f["method"]["type"]["name"]+"."+f["method"]["name"] for f in values["stackTrace"]["frames"]]
    if not frames: continue
    tops[frames[0]]+=1
    for frame in frames:
        if frame.startswith(("dev/stash/","com/backblaze/")):
            stash[frame]+=1
            break
print("Window",begin,end,"JVM CPU samples",tops.total(),"with Stash frames",stash.total())
print("Top sampled methods",tops.most_common(25))
print("First Stash or codec frame",stash.most_common(25))
