#!/usr/bin/env bash
set -euo pipefail
export PATH="$JAVA_HOME/bin:$PATH"
repo=$HOME/.m2/repository
jmh=$repo/org/openjdk/jmh
cp="target/classes:target/jmh:$jmh/jmh-core/1.37/jmh-core-1.37.jar:$jmh/jmh-generator-annprocess/1.37/jmh-generator-annprocess-1.37.jar:$repo/net/sf/jopt-simple/jopt-simple/5.0.4/jopt-simple-5.0.4.jar:$repo/org/apache/commons/commons-math3/3.6.1/commons-math3-3.6.1.jar"
set -x
mvn -B -ntp compile || { sleep 15; mvn -B -ntp compile; }
for jar in \
  org/openjdk/jmh/jmh-core/1.37/jmh-core-1.37.jar \
  org/openjdk/jmh/jmh-generator-annprocess/1.37/jmh-generator-annprocess-1.37.jar \
  net/sf/jopt-simple/jopt-simple/5.0.4/jopt-simple-5.0.4.jar \
  org/apache/commons/commons-math3/3.6.1/commons-math3-3.6.1.jar; do
  if [[ ! -f "$repo/$jar" ]]; then
    mkdir -p "$repo/$(dirname "$jar")"
    curl -fsSL --retry 3 --retry-delay 5 "https://repo.maven.apache.org/maven2/$jar" -o "$repo/$jar" \
      || curl -fsSL --retry 3 --retry-delay 5 "https://maven-central.storage-download.googleapis.com/maven2/$jar" -o "$repo/$jar"
  fi
done
mkdir -p target/jmh
javac -cp "$cp" -proc:full -d target/jmh src/jmh/java/dev/stash/CodecBench.java
mkdir -p results/raw/bench
for i in 1 2 3; do
  java -cp "$cp" org.openjdk.jmh.Main CodecBench.parity -t 1 -f 1 -wi 2 -w 500ms -i 3 -r 500ms -rf json -rff results/raw/bench/loops-"$i".json
done
loop=$(python3 scripts/select-loop.py)
echo "$loop" >results/raw/bench/loop.txt
for i in 1 2 3; do
  java -Dstash.codingLoop="$loop" -cp "$cp" org.openjdk.jmh.Main 'CodecBench.(encode|decodeOne|decodeTwo|crc32c)' -t 1 -f 1 -wi 2 -w 500ms -i 3 -r 500ms -rf json -rff results/raw/bench/jmh-"$i".json
done
