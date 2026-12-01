package example.staticplans;

import com.oracle.truffle.api.interop.InteropLibrary;
import dev.elide.truffledata.rkyv.RkyvPlan;
import dev.elide.truffledata.rkyv.RkyvVector;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.util.Arrays;
import java.util.SplittableRandom;
import org.capnproto.DecodeException;
import org.capnproto.MessageBuilder;
import org.capnproto.Serialize;

/** Reproducible, bounded generative fuzz tests shared by the JVM and Native Image consumers. */
final class FormatProperties {
  @FunctionalInterface
  interface Borrow {
    RkyvVector open(RkyvPlan plan, byte[] archive);
  }

  static void run(Borrow borrow) throws Exception {
    segmentCounts();
    var random = new SplittableRandom(0x726b79766361706eL);
    for (int i = 0; i < 512; i++) {
      long seed = random.nextLong();
      try {
        var input = new SplittableRandom(seed);
        vector(borrow, input, i % 3, i < 6 ? i / 3 : input.nextInt(257));
        frame(input, i);
      } catch (Exception | AssertionError failure) {
        throw new AssertionError("Format property case " + i + ", seed " + seed, failure);
      }
    }
  }

  private static void vector(Borrow borrow, SplittableRandom random, int kind, int count)
      throws Exception {
    int width = new int[] {1, 4, 8}[kind];
    var plan = new RkyvPlan[] {RkyvPlan.BYTES, RkyvPlan.U32, RkyvPlan.I64}[kind];
    int header = (width * count + 3) & ~3;
    var archive = ByteBuffer.allocate(header + 8).order(ByteOrder.LITTLE_ENDIAN);
    long[] expected = new long[count];
    for (int i = 0; i < count; i++) {
      switch (width) {
        case 1 -> {
          byte value = (byte) random.nextInt();
          archive.put(value);
          expected[i] = Byte.toUnsignedLong(value);
        }
        case 4 -> {
          int value = random.nextInt();
          archive.putInt(value);
          expected[i] = Integer.toUnsignedLong(value);
        }
        default -> {
          long value = random.nextLong();
          archive.putLong(value);
          expected[i] = value;
        }
      }
    }
    archive.putInt(header, -header).putInt(header + 4, count);
    var view = borrow.open(plan, archive.array());
    var copy = view.snapshot();
    var interop = InteropLibrary.getUncached();
    check(interop.getArraySize(view) == count && view.bytes().byteSize() == (long) width * count);
    long checksum = 7;
    for (int i = 0; i < count; i++) {
      check(view.get(i) == expected[i] && copy.get(i).equals(expected[i]));
      check(interop.readArrayElement(view, i).equals(expected[i]));
      checksum = checksum * 31 + expected[i];
    }
    check(view.reduce(7, (state, element) -> state * 31 + element) == checksum);
    check(!interop.isArrayElementReadable(view, count));
    byte[] invalid = archive.array().clone();
    ByteBuffer.wrap(invalid).order(ByteOrder.LITTLE_ENDIAN).putInt(header + 4, invalid.length + 1);
    try {
      borrow.open(plan, invalid);
      throw new AssertionError("Accepted a vector extending outside its archive");
    } catch (IllegalArgumentException expectedRejection) {
      // The public backend rejected the archive.
    }
  }

  private static void frame(SplittableRandom random, int iteration) throws Exception {
    var message = new MessageBuilder(iteration % 2 == 0 ? 1 : 256);
    var root = message.initRoot(SampleSchema.Sample.factory);
    long id = random.nextLong();
    byte[] payload = new byte[iteration == 0 ? 0 : random.nextInt(1025)];
    random.nextBytes(payload);
    root.setId(id);
    root.setPayload(payload);
    var output = new ByteArrayOutputStream();
    Serialize.write(Channels.newChannel(output), message);
    byte[] frame = output.toByteArray();
    int prefix = random.nextInt(17);
    int capacity = prefix + frame.length + 8;
    var buffer =
        iteration % 4 < 2 ? ByteBuffer.allocateDirect(capacity) : ByteBuffer.allocate(capacity);
    var order = random.nextBoolean() ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN;
    buffer.order(order).position(prefix).put(frame).limit(prefix + frame.length).position(prefix);
    var reader = Sample.PLAN.borrow(buffer);
    check(reader.getId() == id && Arrays.equals(payload, reader.getPayload().toArray()));
    check(
        buffer.position() == prefix
            && buffer.limit() == prefix + frame.length
            && buffer.order() == order);
    // The full backing buffer remains accessible. Only the caller's logical extent changes.
    buffer.limit(prefix + random.nextInt(frame.length));
    rejectFrame(buffer);
    buffer.limit(capacity);
    rejectFrame(buffer);
  }

  // A one-word first segment contains a null root. Empty trailing segments are valid;
  // their presence exercises table padding and the segment-count boundary.
  private static void segmentCounts() {
    for (int count : new int[] {1, 2, 3, 511, 512, 513}) {
      int header = ((count + 2) / 2) * 8;
      var frame = ByteBuffer.allocate(header + 8).order(ByteOrder.LITTLE_ENDIAN);
      frame.putInt(0, count - 1).putInt(4, 1);
      if (count <= 512) {
        check(Sample.PLAN.borrow(frame).getId() == 0);
        frame.putInt(4, 0);
        rejectFrame(frame);
        frame.putInt(4, -1);
      }
      rejectFrame(frame);
    }
  }

  private static void rejectFrame(ByteBuffer buffer) {
    int position = buffer.position();
    try {
      Sample.PLAN.borrow(buffer);
      throw new AssertionError("Accepted an incomplete or extended frame");
    } catch (DecodeException expected) {
      check(buffer.position() == position);
    }
  }

  private static void check(boolean condition) {
    if (!condition) throw new AssertionError();
  }
}
