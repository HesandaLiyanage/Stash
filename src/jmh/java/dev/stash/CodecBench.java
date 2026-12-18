package dev.stash;

import com.backblaze.erasure.CodingLoop;
import com.backblaze.erasure.ReedSolomon;
import dev.stash.erasure.ErasureCodec;
import java.util.Random;
import java.util.zip.CRC32C;
import org.openjdk.jmh.annotations.*;

@State(Scope.Thread)
public class CodecBench {
    private final ErasureCodec codec = ErasureCodec.STANDARD;
    private final byte[] block = new byte[1<<20];
    private final byte[][] shards = codec.newShardBuffers();
    private final byte[] out = new byte[block.length];
    private final CRC32C crc = new CRC32C();
    private final boolean[] one = {false,true,true,true,true,true};
    private final boolean[] two = {false,false,true,true,true,true};

    @Setup public void setup() {
        new Random(42).nextBytes(block);
        codec.encode(block,block.length,shards);
    }

    @Benchmark public byte[][] encode() {
        codec.encode(block,block.length,shards);
        return shards;
    }
    @Benchmark public byte[] decodeOne() throws Exception {
        codec.decode(shards,one,block.length,out);
        return out;
    }
    @Benchmark public byte[] decodeTwo() throws Exception {
        codec.decode(shards,two,block.length,out);
        return out;
    }
    @Benchmark public long crc32c() {
        crc.reset();
        crc.update(block,0,block.length);
        return crc.getValue();
    }

    @State(Scope.Thread)
    public static class Loop {
        @Param({"0","1","2","3","4","5","6","7","8","9","10","11"})
        public int index;
        ReedSolomon rs;
        @Setup public void setup() {
            var loop = CodingLoop.ALL_CODING_LOOPS[index];
            System.out.println("loop="+loop.getClass().getSimpleName());
            rs = new ReedSolomon(4,2,loop);
        }
    }

    @Benchmark public byte[][] parity(Loop loop) {
        loop.rs.encodeParity(shards,0,block.length/4);
        return shards;
    }
}
