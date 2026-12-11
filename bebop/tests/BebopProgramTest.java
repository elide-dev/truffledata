package dev.elide.truffledata.bebop;

import static dev.elide.truffledata.bebop.BebopType.Scalar.*;
import static dev.elide.truffledata.bebop.BebopType.ref;
import static dev.elide.truffledata.bebop.Fixtures.general;
import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

/**
 * The schema program a native validator interprets is built once and never modified, and must be
 * safely published: any reader that observes a non-null program sees every element store. These
 * tests hold the {@link BebopCodec#program()} publication invariant directly, so the native
 * validators' shared-and-immutable contract holds under concurrent first use.
 */
final class BebopProgramTest {
  private static final int HEADER_WORDS = 16;
  private static final int MAGIC = BebopProgram.MAGIC;

  private static void assertValidProgram(BebopCodec codec, byte[] program) {
    assertNotNull(program, "program must not be null");
    assertTrue(program.length >= HEADER_WORDS * 4, "program shorter than the 16-word header");
    ByteBuffer words = ByteBuffer.wrap(program).order(ByteOrder.LITTLE_ENDIAN);
    assertEquals(MAGIC, words.getInt(0), "magic word");
    int totalWords = words.getInt(15 * 4);
    assertEquals(program.length, totalWords * 4, "total words must match the byte length");
    assertEquals(codec.profile().strict() ? 1 : 0, words.getInt(1 * 4), "strict flag");
    assertEquals(HEADER_WORDS, words.getInt(2 * 4), "root node offset");
  }

  @Test
  void programIsBuiltOnceAndIdempotent() {
    BebopCodec codec = general(ref("Everything"));
    byte[] first = codec.program();
    byte[] second = codec.program();
    assertSame(first, second, "program() must cache and return the same array");
    assertValidProgram(codec, first);
  }

  @Test
  void programIsSafelyPublishedToConcurrentReaders() throws Exception {
    BebopType[] roots = {
      ref("Everything"),
      ref("Table"),
      ref("Tree"),
      ref("Shape"),
      ref("Strict"),
      ref("Skippy"),
      ref("Columns"),
      ref("UserRequest"),
      BebopType.map(STRING, INT32),
      BebopType.map(BOOL, STRING),
      BebopType.array(ref("Empty")),
      BebopType.set(ref("Status")),
      BebopType.fixed(ref("Level"), 3),
      BebopType.array(BYTE),
      STRING,
      TIMESTAMP,
      DURATION,
      FLOAT16,
      BFLOAT16,
      FLOAT32,
      FLOAT64,
      BOOL,
      UINT128,
    };
    for (BebopType root : roots) {
      for (BebopProfile profile : new BebopProfile[] {BebopProfile.GENERAL, Fixtures.STRICT}) {
        BebopCodec codec = BebopCodec.compile(Fixtures.SCHEMA, root, profile, BebopLimits.DEFAULT);
        raceFirstUse(codec);
      }
    }
  }

  private static void raceFirstUse(BebopCodec codec) throws Exception {
    int threads = 8;
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      CountDownLatch start = new CountDownLatch(1);
      List<Future<byte[]>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  start.await();
                  return codec.program();
                }));
      }
      start.countDown();
      byte[] first = null;
      for (Future<byte[]> future : futures) {
        byte[] program = future.get();
        assertValidProgram(codec, program);
        if (first == null) first = program;
        else assertArrayEquals(first, program, "concurrent readers saw different programs");
      }
    }
  }
}
