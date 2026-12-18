package example.staticplans;

import com.oracle.truffle.api.interop.InteropLibrary;
import dev.elide.truffledata.DataLibrary;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.capnp.CapnpPlan;
import dev.elide.truffledata.capnp.CapnpProjection;
import dev.elide.truffledata.rkyv.FfmRkyv;
import dev.elide.truffledata.rkyv.SvmRkyv;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.capnproto.DecodeException;
import org.capnproto.MessageBuilder;
import org.capnproto.ReaderOptions;
import org.capnproto.Serialize;
import org.graalvm.nativeimage.ImageInfo;

public final class Acceptance {
  private static void check(boolean condition) {
    if (!condition) throw new AssertionError();
  }

  private static void rejects(Class<? extends RuntimeException> expected, Runnable read) {
    try {
      read.run();
    } catch (RuntimeException failure) {
      if (expected.isInstance(failure)) return;
      throw failure;
    }
    throw new AssertionError("Expected rejection");
  }

  private static void capnp(int firstSegmentWords) throws Exception {
    var message = new MessageBuilder(firstSegmentWords);
    var root = message.initRoot(SampleSchema.Sample.factory);
    root.setId(42);
    root.setPayload(new byte[] {1, 2, 3});
    var output = new ByteArrayOutputStream();
    Serialize.write(Channels.newChannel(output), message);
    byte[] frame = output.toByteArray();
    ByteBuffer direct = ByteBuffer.allocateDirect(frame.length + 3);
    direct.position(3).put(frame).position(3);
    var reader = Sample.PLAN.borrow(direct);
    check(direct.position() == 3 && reader.getId() == 42);
    var payload = reader.getPayload().asByteBuffer();
    check(payload.isReadOnly() && payload.get(2) == 3);
    var projection =
        new CapnpProjection<>(
            Sample.PLAN, Schema.of(Field.requiredLong("id")), (sample, ordinal) -> sample.getId());
    var row = projection.borrow(direct);
    check(DataLibrary.factory().getUncached().read(row, 0).equals(42L));
    var tooSmall = new CapnpPlan<>(SampleSchema.Sample.factory, new ReaderOptions(1, 8));
    rejects(DecodeException.class, () -> tooSmall.borrow(direct));
    rejects(DecodeException.class, () -> Sample.PLAN.borrow(direct.slice(3, frame.length - 1)));
    rejects(
        DecodeException.class,
        () -> Sample.PLAN.borrow(ByteBuffer.wrap(Arrays.copyOf(frame, frame.length + 8))));
  }

  public static void main(String[] args) throws Exception {
    if (ImageInfo.inImageCode() && args.length == 1 && args[0].equals("--measure")) {
      BorrowProbe.run();
      return;
    }
    capnp(1); // The upstream writer emits far pointers across segments.
    capnp(64);
    // A complete frame with a far root pointing to a missing segment or landing pad.
    for (int count : new int[] {1, 2}) {
      int table = count * 8;
      var frame = ByteBuffer.allocate(table + 8 * count).order(ByteOrder.LITTLE_ENDIAN);
      frame.putInt(0, count - 1).putInt(4, 1);
      if (count == 2) frame.putInt(8, 1);
      for (long pointer : new long[] {((long) count << 32) | 2, ((long) (count - 1) << 32) | 10}) {
        frame.putLong(table, pointer);
        rejects(DecodeException.class, () -> Sample.PLAN.borrow(frame));
        check(frame.position() == 0);
      }
    }
    check(Arrays.equals(new byte[] {8, 7}, Flat.PLAN.encode(Flat.PLAN.decode(new byte[] {8, 7}))));
    // rkyv::to_bytes(&vec![0x10203040u32, u32::MAX]), also exercised in the Rust producer test.
    byte[] archive =
        ByteBuffer.allocate(16)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x10203040)
            .putInt(-1)
            .putInt(-8)
            .putInt(2)
            .array();
    byte[] record =
        ByteBuffer.allocate(24)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x10203040)
            .putInt(-1)
            .putLong(77)
            .putInt(-16)
            .putInt(2)
            .array();
    if (ImageInfo.inImageCode()) {
      var backend = new SvmRkyv();
      FormatProperties.run((plan, bytes) -> backend.borrow(plan, bytes, 0, bytes.length));
      check(backend.borrow(RecordValues.PLAN, record, 0, record.length).get(0) == 0x10203040);
      var view = backend.borrow(Numbers.PLAN, archive, 0, archive.length);
      check(view.get(0) == 0x10203040 && view.get(1) == 0xffffffffL);
      byte[] padded = new byte[archive.length + 16];
      System.arraycopy(archive, 0, padded, 8, archive.length);
      var slice = backend.borrow(Numbers.PLAN, padded, 8, archive.length);
      check(slice.size() == 2 && slice.get(1) == 0xffffffffL);
      check(InteropLibrary.getUncached().readArrayElement(slice, 1).equals(0xffffffffL));
      check(slice.reduce(0L, Long::sum) == 0x10203040L + 0xffffffffL);
      rejects(IndexOutOfBoundsException.class, () -> slice.get(-1));
      rejects(IndexOutOfBoundsException.class, () -> slice.get(2));
      rejects(IllegalArgumentException.class, () -> backend.borrow(Numbers.PLAN, archive, 0, 3));
      // Exercise both sides of the bounded-leaf threshold.
      for (int words : new int[] {16382, 16383}) {
        var large = ByteBuffer.allocate(words * 4 + 8).order(ByteOrder.LITTLE_ENDIAN);
        large.putInt(0, 42).putInt(words * 4, -words * 4).putInt(words * 4 + 4, words);
        check(backend.borrow(Numbers.PLAN, large.array(), 0, large.capacity()).get(0) == 42);
      }
      var path = Files.createTempFile("rkyv", ".archive");
      try {
        Files.write(path, archive);
        try (var channel = FileChannel.open(path)) {
          var mapped = backend.map(Numbers.PLAN, channel, 0, archive.length);
          var borrowed = mapped.view();
          try (mapped) {
            check(borrowed.get(1) == 0xffffffffL && borrowed.bytes().isMapped());
            var otherThread =
                new java.util.concurrent.FutureTask<Void>(
                    () -> {
                      rejects(WrongThreadException.class, () -> borrowed.get(0));
                      return null;
                    });
            Thread.startVirtualThread(otherThread);
            otherThread.get();
          }
          rejects(IllegalStateException.class, () -> borrowed.get(1));
        }
      } finally {
        Files.delete(path);
      }
    } else {
      try (var library = Arena.ofConfined()) {
        var backend = new FfmRkyv(Path.of(args[0]), library);
        try (var corpus = Arena.ofConfined()) {
          FormatProperties.run(
              (plan, bytes) -> {
                var input = corpus.allocate(bytes.length, 8);
                input.copyFrom(java.lang.foreign.MemorySegment.ofArray(bytes));
                return backend.borrow(plan, input);
              });
        }
        var storage = Arena.ofConfined();
        var segment = storage.allocate(archive.length, 8);
        segment.copyFrom(java.lang.foreign.MemorySegment.ofArray(archive));
        var struct = storage.allocate(record.length, 8);
        struct.copyFrom(java.lang.foreign.MemorySegment.ofArray(record));
        check(backend.borrow(RecordValues.PLAN, struct).get(1) == 0xffffffffL);
        var view = backend.borrow(Numbers.PLAN, segment);
        check(view.size() == 2 && view.get(1) == 0xffffffffL && view.bytes().isReadOnly());
        check(view.bytes().address() == segment.address());
        check(view.snapshot().get(0).equals(0x10203040L));
        rejects(
            IllegalArgumentException.class,
            () -> backend.borrow(Numbers.PLAN, segment.asSlice(0, 3)));
        storage.close();
        rejects(IllegalStateException.class, () -> view.get(0));
      }
    }
  }
}
