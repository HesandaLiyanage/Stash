package dev.stash.storage;

import java.nio.file.*;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PublicationTest {
    @TempDir Path root;
    LocalStore disk;

    @BeforeEach void create() throws Exception {
        disk = new LocalStore(root);
        disk.createBucket("photos");
    }

    private ObjectMeta stage(int n) throws Exception {
        var m = new ObjectMeta("key",1,"etag","text/plain",Instant.EPOCH,
                "data-170000000000"+n+"-"+UUID.randomUUID(),0,4,2,1048576);
        String tmp = "prepare-"+UUID.randomUUID();
        var write = disk.begin("photos","key",tmp);
        write.out().write(n);
        disk.seal(write);
        disk.install("photos",m,tmp);
        return m;
    }

    @Test void incompleteSwitchCanRevertEvenAfterRestart() throws Exception {
        var before = stage(1);
        var interrupted = stage(2);
        disk = new LocalStore(root);
        disk.recover();
        disk.settle("photos","key",interrupted.dataFile(),false);
        disk.settle("photos","key",interrupted.dataFile(),false);
        assertEquals(before,disk.label("photos","key"));
        try (var in = disk.open("photos","key").channel()) {
            assertEquals(1,in.size());
        }
    }

    @Test void lateRollbackCannotUndoSubsequentCommit() throws Exception {
        stage(1);
        var interrupted = stage(2);
        var winner = stage(3);
        disk.settle("photos","key",interrupted.dataFile(),false);
        disk.settle("photos","key",winner.dataFile(),true);
        disk.settle("photos","key",winner.dataFile(),true);
        assertEquals(winner,disk.label("photos","key"));
        try (var files = Files.walk(root)) {
            assertEquals(1,files.filter(p->p.getFileName().toString().startsWith("data-")).count());
        }
    }
}
