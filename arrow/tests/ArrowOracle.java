package dev.elide.truffledata.arrow;

import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.DataNull;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.VarBinaryVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;

/** Apache Arrow Java is only on this test's classpath. The two producers never share IPC code. */
final class ArrowOracle {
  private static final Schema SCHEMA =
      new Schema(
          List.of(
              Field.notNullable("id", new ArrowType.Int(64, true)),
              Field.nullable("key", new ArrowType.Int(64, true)),
              Field.nullable("value", new ArrowType.FloatingPoint(FloatingPointPrecision.DOUBLE)),
              Field.nullable("ok", ArrowType.Bool.INSTANCE),
              Field.nullable("é🦀", ArrowType.Utf8.INSTANCE),
              Field.nullable("bytes", ArrowType.Binary.INSTANCE)));

  private static final class Fixture {
    final long[] ids;
    final long[] keys;
    final double[] numbers;
    final boolean[] flags;
    final String[] texts;
    final byte[][] blobs;
    final byte[][] masks;

    Fixture(int count, Random random) {
      ids = new long[count];
      keys = new long[count];
      numbers = new double[count];
      flags = new boolean[count];
      texts = new String[count];
      blobs = new byte[count][];
      masks = new byte[3][(count + 7) / 8];
      for (int i = 0; i < count; i++) {
        ids[i] =
            switch (i) {
              case 0 -> Long.MIN_VALUE;
              case 1 -> Long.MAX_VALUE;
              default -> random.nextLong();
            };
        keys[i] = random.nextLong();
        numbers[i] =
            switch (i) {
              case 0 -> Double.longBitsToDouble(0x7ff8000000000123L);
              case 1 -> -0.0;
              case 2 -> Double.POSITIVE_INFINITY;
              case 3 -> Double.NEGATIVE_INFINITY;
              default -> random.nextDouble();
            };
        flags[i] = random.nextBoolean();
        for (byte[] bits : masks) {
          if (i < 4 || (i > 4 && random.nextBoolean())) bits[i >>> 3] |= (byte) (1 << (i & 7));
        }
        texts[i] =
            switch (i % 5) {
              case 0 -> "A\0🦀é水";
              case 1 -> "";
              case 2 -> null;
              case 3 -> "x".repeat(128);
              default -> Long.toString(keys[i]);
            };
        blobs[i] =
            switch (i % 4) {
              case 0 -> new byte[] {0, -1, -128, 127};
              case 1 -> null;
              case 2 -> new byte[0];
              default -> {
                byte[] bytes = new byte[random.nextInt(96)];
                random.nextBytes(bytes);
                yield bytes;
              }
            };
      }
    }

    private boolean valid(int mask, int i) {
      return (masks[mask][i >>> 3] & (1 << (i & 7))) != 0;
    }

    byte[] encode(Arrow codec) {
      return codec.encode(
          ArrowColumn.longs("id", ids),
          ArrowColumn.longs("key", keys, masks[0]),
          ArrowColumn.doubles("value", numbers, masks[1]),
          ArrowColumn.booleans("ok", flags, masks[2]),
          ArrowColumn.strings("é🦀", texts),
          ArrowColumn.binary("bytes", blobs));
    }

    void populate(VectorSchemaRoot root) {
      root.allocateNew();
      for (int i = 0; i < ids.length; i++) {
        ((BigIntVector) root.getVector(0)).setSafe(i, ids[i]);
        if (valid(0, i)) ((BigIntVector) root.getVector(1)).setSafe(i, keys[i]);
        if (valid(1, i)) ((Float8Vector) root.getVector(2)).setSafe(i, numbers[i]);
        if (valid(2, i)) ((BitVector) root.getVector(3)).setSafe(i, flags[i] ? 1 : 0);
        if (texts[i] != null)
          ((VarCharVector) root.getVector(4)).setSafe(i, texts[i].getBytes(StandardCharsets.UTF_8));
        if (blobs[i] != null) ((VarBinaryVector) root.getVector(5)).setSafe(i, blobs[i]);
      }
      root.setRowCount(ids.length);
    }

    void verifyStock(RootAllocator allocator, byte[] input) throws IOException {
      try (var reader = new ArrowStreamReader(new ByteArrayInputStream(input), allocator)) {
        reader.setValidateBatches(true);
        assertTrue(reader.loadNextBatch());
        var root = reader.getVectorSchemaRoot();
        assertEquals(SCHEMA, root.getSchema());
        assertEquals(ids.length, root.getRowCount());
        for (int i = 0; i < ids.length; i++) {
          assertEquals(ids[i], ((BigIntVector) root.getVector(0)).get(i));
          for (int m = 0; m < 3; m++) assertEquals(!valid(m, i), root.getVector(m + 1).isNull(i));
          if (valid(0, i)) assertEquals(keys[i], ((BigIntVector) root.getVector(1)).get(i));
          if (valid(1, i))
            assertEquals(
                Double.doubleToRawLongBits(numbers[i]),
                Double.doubleToRawLongBits(((Float8Vector) root.getVector(2)).get(i)));
          if (valid(2, i)) assertEquals(flags[i] ? 1 : 0, ((BitVector) root.getVector(3)).get(i));
          assertEquals(texts[i] == null, root.getVector(4).isNull(i));
          if (texts[i] != null)
            assertArrayEquals(
                texts[i].getBytes(StandardCharsets.UTF_8),
                ((VarCharVector) root.getVector(4)).get(i));
          assertEquals(blobs[i] == null, root.getVector(5).isNull(i));
          if (blobs[i] != null)
            assertArrayEquals(blobs[i], ((VarBinaryVector) root.getVector(5)).get(i));
        }
        assertFalse(reader.loadNextBatch());
      }
    }

    void verifyBatch(ArrowBatch batch) {
      assertEquals(ids.length, batch.size());
      assertEquals(SCHEMA.getFields().size(), batch.schema().size());
      for (int j = 0; j < batch.schema().size(); j++) {
        Field expected = SCHEMA.getFields().get(j);
        assertEquals(expected.getName(), batch.schema().field(j).name());
        assertEquals(expected.isNullable(), batch.schema().field(j).nullable());
      }
      for (int i = 0; i < ids.length; i++) {
        assertEquals(ids[i], batch.column(0).getLong(i));
        for (int m = 0; m < 3; m++) assertEquals(!valid(m, i), batch.column(m + 1).isNull(i));
        if (valid(0, i)) assertEquals(keys[i], batch.column(1).getLong(i));
        if (valid(1, i))
          assertEquals(
              Double.doubleToRawLongBits(numbers[i]),
              Double.doubleToRawLongBits(batch.column(2).getDouble(i)));
        if (valid(2, i)) assertEquals(flags[i], batch.column(3).getBoolean(i));
        if (texts[i] == null) assertSame(DataNull.INSTANCE, batch.column(4).get(i));
        else {
          assertEquals(texts[i], batch.column(4).getString(i));
          assertEquals(texts[i].length(), batch.column(4).length(i));
        }
        if (blobs[i] == null) assertTrue(batch.column(5).isNull(i));
        else {
          var blob = batch.column(5).getBinary(i);
          assertEquals(blobs[i].length, blob.size());
          for (int j = 0; j < blob.size(); j++)
            assertEquals(Byte.toUnsignedLong(blobs[i][j]), blob.get(j));
        }
      }
    }
  }

  private static byte[] stock(VectorSchemaRoot root, int batches) throws IOException {
    var bytes = new ByteArrayOutputStream();
    try (var writer = new ArrowStreamWriter(root, null, bytes)) {
      writer.start();
      for (int i = 0; i < batches; i++) writer.writeBatch();
      writer.end();
    }
    return bytes.toByteArray();
  }

  @Test
  void independentReadersAndWriters() throws IOException {
    var random = new Random(0xA22057L);
    try (var arena = Arena.ofConfined();
        var allocator = new RootAllocator(64L << 20)) {
      var codec = new Arrow(new FfmArrow(Path.of(System.getProperty("arrow.library")), arena));
      for (int n : new int[] {0, 1, 7, 8, 9, 15, 16, 17, 31, 32, 33, 63, 64, 65, 257, 1024}) {
        var fixture = new Fixture(n, random);
        fixture.verifyStock(allocator, fixture.encode(codec));
        try (var root = VectorSchemaRoot.create(SCHEMA, allocator)) {
          fixture.populate(root);
          try (var batch = codec.borrow(stock(root, 1))) {
            fixture.verifyBatch(batch);
            fixture.verifyStock(allocator, codec.encode(batch));
          }
        }
      }
    }
  }

  @Test
  void rejectsOutOfProfileStreams() throws IOException {
    var int32 = new Schema(List.of(Field.nullable("id", new ArrowType.Int(32, true))));
    try (var arena = Arena.ofConfined();
        var allocator = new RootAllocator(64L << 20);
        var mixed = VectorSchemaRoot.create(SCHEMA, allocator);
        var other = VectorSchemaRoot.create(int32, allocator)) {
      var codec = new Arrow(new FfmArrow(Path.of(System.getProperty("arrow.library")), arena));
      new Fixture(2, new Random(7)).populate(mixed);
      other.allocateNew();
      other.setRowCount(1);
      assertThrows(IllegalArgumentException.class, () -> codec.borrow(stock(mixed, 0)));
      assertThrows(IllegalArgumentException.class, () -> codec.borrow(stock(mixed, 2)));
      assertThrows(IllegalArgumentException.class, () -> codec.borrow(stock(other, 1)));
    }
  }
}
