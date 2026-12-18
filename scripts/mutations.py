"""Mutate isolated source copies. A compilation failure does not count as a kill."""
import pathlib, shutil, subprocess, tempfile, xml.etree.ElementTree as ET
root = pathlib.Path(__file__).resolve().parents[1]
cases = [
    ("erasure/ErasureStore","if ((int) crc.getValue() == crcBytes.getInt(0))","if (true)",
     "ErasureStoreTest#bitRotInAPieceIsFoundByItsCrcAndRebuilt"),
    ("cluster/Coordinator","R=4, W=5","R=4, W=4","ClusterTest#quorumAndRepair"),
    ("cluster/Coordinator","!m.tombstone() && (prefix","true && (prefix","ClusterTest#quorumAndRepair"),
    ("erasure/ErasureStore","if (behind)","if (false)","ErasureStoreTest#crashBetweenDiskCommitsIsRolledForwardByRecovery")
]
for path,old,new,test in cases:
    with tempfile.TemporaryDirectory() as tmp:
        cwd = pathlib.Path(tmp)
        shutil.copytree(root/"src",cwd/"src")
        shutil.copy(root/"pom.xml",cwd)
        src = cwd/("src/main/java/dev/stash/"+path+".java")
        original = src.read_text()
        assert original.count(old)==1
        src.write_text(original.replace(old,new))
        cmd = ["mvn","-B","-ntp","test","-Dtest="+test]
        print(path,old,"=>",new,cmd,flush=True)
        process = subprocess.run(cmd,cwd=cwd,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,timeout=150)
        reports = list((cwd/"target/surefire-reports").glob("TEST-*.xml"))
        if not reports:
            print(process.stdout[-3000:])
            raise RuntimeError("missing mutation report")
        case = ET.parse(reports[0]).find(".//testcase")
        result = case.find("failure")
        if result is None: result = case.find("error")
        if not process.returncode or result is None:
            raise RuntimeError("survived "+test)
        print("KILLED",case.attrib["name"],result.attrib,flush=True)
