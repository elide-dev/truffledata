package dev.elide.truffledata.arrow;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.elide.truffledata.Batch;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataArray;
import dev.elide.truffledata.DataLibrary;
import dev.elide.truffledata.DataNull;
import dev.elide.truffledata.Field;
import dev.elide.truffledata.Limits;
import dev.elide.truffledata.truffle.TruffleData;
import java.lang.foreign.Arena;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

final class ArrowTest {
  private static Arrow codec(Arena arena) {
    return new Arrow(new FfmArrow(Path.of(System.getProperty("arrow.library")), arena));
  }

  private static byte[] mixed(Arrow codec) {
    return codec.encode(
        ArrowColumn.longs("id", new long[] {Long.MIN_VALUE, -1, Long.MAX_VALUE}),
        ArrowColumn.doubles("value", new double[] {-0.0, Double.NaN, 42.5}, new byte[] {5}),
        ArrowColumn.booleans("flag", new boolean[] {true, false, false}),
        ArrowColumn.strings("名前", new String[] {"é⛵😀", "", null}),
        ArrowColumn.binary("raw", new byte[][] {{-1, 0}, null, {}}));
  }

  @Test
  void rejectsOtherAbiBeforeReadingData() {
    try (var arena = Arena.ofConfined()) {
      var other = Path.of(System.getProperty("arrow.other"));
      var failure = assertThrows(IllegalStateException.class, () -> new FfmArrow(other, arena));
      assertEquals("Myna/Arrow ABI fingerprint mismatch", failure.getMessage());
    }
  }

  @Test
  void typedAndGuestAccess() throws Exception {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      byte[] input = mixed(codec);
      try (var batch = codec.decode(input)) {
        Arrays.fill(input, (byte) 0);
        var guest = InteropLibrary.getUncached();
        var data = DataLibrary.factory().getUncached();
        var guestBatch = TruffleData.guest(batch);
        assertTrue(guest.hasArrayElements(guestBatch));
        assertEquals(3, guest.getArraySize(guestBatch));
        assertFalse(guest.isArrayElementReadable(guestBatch, Long.MAX_VALUE));
        assertThrows(InvalidArrayIndexException.class, () -> guest.readArrayElement(guestBatch, -1));
        var guestFirst = guest.readArrayElement(guestBatch, 0);
        ArrowRow first = (ArrowRow) TruffleData.unwrap(guestFirst);
        var second = batch.row(1);
        var last = batch.row(2);
        assertSame(batch.schema(), data.getSchema(first));
        assertSame(batch, first.batch());
        assertEquals(0, first.index());
        assertEquals(1, second.index());
        assertFalse(first.isNull(3));
        assertTrue(last.isNull(3));
        assertEquals("é⛵😀", first.getString(3));
        assertEquals(2, first.getBinary(4).size());
        assertEquals(Field.Kind.INT64, batch.column(0).kind());
        assertEquals(5, guest.getArraySize(guestFirst));
        assertTrue(guest.hasMembers(guestFirst));
        assertEquals("é⛵😀", guest.readMember(guestFirst, "名前"));
        assertEquals(-1L, guest.readArrayElement(TruffleData.guest(second), 0));
        assertEquals(Long.MIN_VALUE, data.readLong(first, 0));
        assertEquals(Long.MAX_VALUE, batch.column(0).getLong(2));
        assertEquals(-0.0, data.readDouble(first, 1));
        assertEquals(42.5, batch.column(1).getDouble(2));
        assertTrue(data.readBoolean(first, 2));
        assertFalse(batch.column(2).getBoolean(1));
        assertEquals("", batch.column(3).getString(1));
        assertTrue(batch.column(3).isNull(2));
        assertSame(DataNull.INSTANCE, data.read(last, 3));
        assertTrue(data.isPresent(second, 1));
        assertSame(
            DataNull.INSTANCE,
            assertThrows(UnexpectedResultException.class, () -> data.readDouble(second, 1))
                .getResult());
        assertEquals(
            true,
            assertThrows(UnexpectedResultException.class, () -> data.readLong(first, 2))
                .getResult());
        assertEquals(
            -1L,
            assertThrows(UnexpectedResultException.class, () -> data.readBoolean(second, 0))
                .getResult());
        assertThrows(ContractViolation.class, () -> batch.column(1).getDouble(1));
        assertThrows(ContractViolation.class, () -> batch.column(3).getLong(0));
        assertThrows(ContractViolation.class, () -> batch.column(0).length(0));
        assertThrows(IndexOutOfBoundsException.class, () -> batch.column(0).getLong(3));
        assertThrows(IndexOutOfBoundsException.class, () -> batch.row(-1));
        var guestBinary = guest.readMember(guestFirst, "raw");
        var binary = (ArrowBinary) TruffleData.unwrap(guestBinary);
        assertEquals(2, guest.getArraySize(guestBinary));
        assertEquals(255L, guest.readArrayElement(guestBinary, 0));
        assertEquals(0, binary.get(1));
        assertThrows(
            InvalidArrayIndexException.class,
            () -> guest.readArrayElement(guestBinary, Long.MAX_VALUE));
        assertThrows(IndexOutOfBoundsException.class, () -> binary.get(-1));
        assertEquals(0, batch.column(4).getBinary(2).size());
        assertThrows(ContractViolation.class, () -> new DataArray(new Object[] {binary}));
        assertThrows(ContractViolation.class, () -> new DataArray(new Object[] {first}));
      }
    }
  }

  @Test
  void repeatedAndDistinctLongStringsAcrossColumns() {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      String stem = "München-東京-😀".repeat(48);
      String[] texts = {
        "a".repeat(4096), stem + "14", stem, stem + "💡", "x" + stem, "あ".repeat(1366), "", null
      };
      String[] other = texts.clone();
      other[1] = "🌎".repeat(128);
      ArrowVector first;
      try (var batch =
          codec.borrow(
              codec.encode(ArrowColumn.strings("s", texts), ArrowColumn.strings("t", other)))) {
        first = batch.column(0);
        assertEquals(texts[0], first.getString(0));
        assertEquals(texts[1], first.getString(1));
        for (int i = texts.length - 2; i >= 0; i--) {
          assertEquals(texts[i], batch.row(i).read(0));
          assertEquals(texts[i].length(), first.length(i));
          assertEquals(other[i], batch.column(1).getString(i));
        }
        assertTrue(first.isNull(texts.length - 1));
      }
      assertThrows(IllegalStateException.class, () -> first.getString(1));
    }
  }

  @Test
  void mixedWidthColumnsMatchOriginalUnicodeScalars() {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      var random = new java.util.Random(83);
      String[] texts = new String[256];
      for (int i = 0; i < texts.length; i++) {
        var text = new StringBuilder().append(i).append("Aé水🌞");
        for (int j = 0; j < 128 + i; j++) {
          int cp = random.nextInt(Character.MAX_CODE_POINT + 1);
          if (cp < 0xd800 || cp > 0xdfff) text.appendCodePoint(cp);
        }
        texts[i] = text.append("é".repeat(i % 2)).append("x".repeat(i % 4)).toString();
      }
      texts[1] = "日本語".repeat(128);
      texts[2] = "b".repeat(128);
      texts[3] = "Aß水🌎".repeat(409) + "🎯é";
      try (var batch = codec.borrow(codec.encode(ArrowColumn.strings("s", texts)))) {
        var strings = batch.column(0);
        String[] results = new String[texts.length];
        for (int i = 0; i < texts.length; i++) results[i] = strings.getString(i);
        assertArrayEquals(texts, results);
      }
    }
  }

  @Test
  void accessorIdentityAndFieldLayout() throws Exception {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      byte[] input = mixed(codec);
      try (var a = codec.borrow(input);
          var b = codec.borrow(input);
          var other = codec.borrow(codec.encode(ArrowColumn.longs("id", new long[] {1})))) {
        assertSame(a.schema(), b.schema());
        var row = b.row(0);
        var id = TruffleData.accessor(a.row(2), 0);
        assertSame(id, TruffleData.accessor(row, 0));
        assertTrue(id.accepts(row));
        assertEquals(Long.MIN_VALUE, id.readLong(row));
        assertEquals(-0.0, TruffleData.accessor(row, 1).readDouble(row));
        assertTrue(TruffleData.accessor(row, 2).readBoolean(row));
        assertEquals(4, TruffleData.accessor(row, 3).length(row));
        assertEquals(2, TruffleData.accessor(row, 4).length(row));
        assertTrue(TruffleData.accessor(row, 3).present(b.row(2)));
        assertSame(DataNull.INSTANCE, TruffleData.accessor(row, 3).read(b.row(2)));
        assertThrows(
            ContractViolation.class, () -> TruffleData.accessor(row, 3).length(b.row(2)));
        assertFalse(id.accepts(other.row(0)));
        assertThrows(ContractViolation.class, () -> id.read(other.row(0)));
        var detached = b.snapshot(Limits.DEFAULT);
        assertFalse(id.accepts(detached.row(0)));
        assertThrows(ContractViolation.class, () -> id.readLong(detached.row(0)));
      }
      byte[] duplicate =
          codec.encode(
              ArrowColumn.longs("x", new long[] {0}), ArrowColumn.longs("x", new long[] {1}));
      try (var batch = codec.borrow(duplicate)) {
        var guest = InteropLibrary.getUncached();
        assertFalse(batch.schema().uniqueNames());
        assertThrows(
            UnknownIdentifierException.class,
            () -> guest.readMember(TruffleData.guest(batch.row(0)), "x"));
        assertEquals(1L, batch.row(0).read(1));
      }
    }
  }

  @Test
  void lifetimesAndBudgets() throws Exception {
    ArrowBatch batch;
    try (var arena = Arena.ofConfined();
        var executor = Executors.newSingleThreadExecutor()) {
      var codec = codec(arena);
      batch = codec.borrow(mixed(codec));
      executor
          .submit(() -> {
            assertThrows(IllegalStateException.class, batch::size);
            assertThrows(IllegalStateException.class, batch::close);
            assertThrows(IllegalStateException.class, () -> codec.borrow(new byte[0]));
          })
          .get();
    }
    var row = batch.row(0);
    var id = TruffleData.accessor(row, 0);
    var vector = batch.column(4);
    var bytes = vector.getBinary(0);
    var saved = bytes.snapshot();
    assertThrows(ContractViolation.class, () -> batch.snapshot(new Limits(3, 5, 17, 7)));
    assertThrows(ContractViolation.class, () -> batch.snapshot(new Limits(3, 5, 16, 8)));
    Batch copy = batch.snapshot(new Limits(3, 5, 17, 8));
    batch.close();
    batch.close();
    assertThrows(IllegalStateException.class, () -> row.read(0));
    assertThrows(IllegalStateException.class, () -> id.readLong(row));
    assertThrows(IllegalStateException.class, () -> vector.get(0));
    assertThrows(IllegalStateException.class, bytes::snapshot);
    assertThrows(IllegalStateException.class, bytes::size);
    assertThrows(IllegalStateException.class, () -> bytes.get(0));
    assertEquals(255L, saved.get(0));
    assertEquals("é⛵😀", copy.row(0).get(3));
    assertEquals(255L, ((DataArray) copy.row(0).get(4)).get(0));
  }

  @Test
  void borrowedOffsetCannotEscapeItsColumnAndCopyStaysIndependent() {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      var input = codec.encode(ArrowColumn.strings("s", new String[] {"abc"}));
      try (var copy = codec.decode(input);
          var borrowed = codec.borrow(input)) {
        // Deliberately violate the immutable borrow to exercise the defensive span guard.
        int offsets =
            ByteBuffer.wrap(borrowed.directory)
                .order(ByteOrder.LITTLE_ENDIAN)
                .getInt(Arrow.HEADER + 20);
        ByteBuffer.wrap(input).order(ByteOrder.LITTLE_ENDIAN).putInt(offsets + 4, 4);
        assertThrows(IllegalStateException.class, () -> borrowed.column(0).getString(0));
        assertThrows(IllegalArgumentException.class, () -> codec.encode(borrowed));
        assertEquals("abc", copy.column(0).getString(0));
      }
    }
  }

  @Test
  void encodeToCallerBufferAndRejectTruncation() {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      var input = mixed(codec);
      try (var batch = codec.borrow(input)) {
        int length = codec.encode(batch, new byte[0]);
        assertTrue(length > 8);
        assertEquals(length, codec.encode(batch, new byte[length - 1]));
        byte[] wire = new byte[length];
        assertEquals(length, codec.encode(batch, wire));
        assertArrayEquals(codec.encode(batch), wire);
        assertThrows(IllegalArgumentException.class, () -> codec.encode(batch, input));
        try (var again = codec.borrow(wire)) {
          assertSame(batch.schema(), again.schema());
          assertEquals("é⛵😀", again.column(3).getString(0));
        }
        try (var eof = codec.borrow(Arrays.copyOf(wire, length - 8))) {
          assertEquals(3, eof.size());
        }
        for (int n : new int[] {0, 1, 7, 8, 32, length - 9, length - 1, length + 1})
          assertThrows(IllegalArgumentException.class, () -> codec.borrow(Arrays.copyOf(wire, n)));
      }
    }
  }

  @Test
  void inputContractsAndEmptyBatches() {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      assertThrows(
          IllegalArgumentException.class, () -> ArrowColumn.longs("x", new long[9], new byte[1]));
      assertThrows(IllegalArgumentException.class, () -> ArrowColumn.longs("\ud800", new long[0]));
      assertThrows(
          IllegalArgumentException.class,
          () -> codec.encode(ArrowColumn.strings("bad", new String[] {"\udc00"})));
      assertThrows(
          IllegalArgumentException.class,
          () -> codec.encode(ArrowColumn.binary("raw", new byte[][] {null}, false)));
      assertThrows(
          IllegalArgumentException.class,
          () ->
              codec.encode(
                  ArrowColumn.longs("x", new long[0]), ArrowColumn.doubles("y", new double[1])));
      try (var empty = codec.borrow(codec.encode())) {
        assertEquals(0, empty.snapshot(Limits.DEFAULT).size());
        assertEquals(0, empty.schema().size());
      }
      try (var empty =
          codec.borrow(
              codec.encode(
                  ArrowColumn.strings("", new String[0], false),
                  ArrowColumn.binary("z", new byte[0][])))) {
        assertEquals(0, empty.size());
        assertEquals(0, empty.column(1).size());
        assertFalse(empty.schema().field(0).nullable());
      }
      boolean[] flags = new boolean[10];
      flags[8] = true;
      var wire =
          codec.encode(
              ArrowColumn.booleans("b", flags, new byte[] {-1, 1}),
              ArrowColumn.longs("l", new long[10], new byte[] {0, 2}),
              ArrowColumn.doubles("d", new double[10]));
      try (var batch = codec.borrow(wire)) {
        assertTrue(batch.column(0).getBoolean(8));
        assertTrue(batch.column(0).isNull(9));
        assertTrue(batch.column(1).isNull(8));
        assertFalse(batch.column(1).isNull(9));
      }
    }
  }

  @Test
  void reusableTypedWorkspaceClearsPriorBitsAndOffsets() {
    try (var arena = Arena.ofConfined()) {
      var codec = codec(arena);
      String[] texts = {"a", null, "é"};
      boolean[] flags = {false, true, false};
      byte[] bitmap = {3};
      byte[][] payloads = {null, {}, {-1, 2}};
      ArrowColumn[] columns = {
        ArrowColumn.strings("text", texts),
        ArrowColumn.booleans("flags", flags, bitmap),
        ArrowColumn.binary("blob", payloads),
        ArrowColumn.longs("numeric", new long[] {1, 2, 3})
      };
      byte[] work = new byte[codec.workspaceSize(columns)];
      Arrays.fill(work, (byte) -1);
      byte[] expected = codec.encode(columns);
      byte[] out = new byte[expected.length];
      assertEquals(out.length, codec.encode(work, out, columns));
      assertArrayEquals(expected, out);
      flags[1] = false;
      texts[0] = null;
      payloads[2] = null;
      expected = codec.encode(columns);
      byte[] small = new byte[] {42};
      assertEquals(expected.length, codec.encode(work, small, columns));
      assertEquals(42, small[0]);
      assertEquals(expected.length, codec.encode(work, out, columns));
      assertArrayEquals(expected, Arrays.copyOf(out, expected.length));
      assertThrows(IllegalArgumentException.class, () -> codec.encode(work, work, columns));
      assertThrows(IllegalArgumentException.class, () -> codec.encode(work, bitmap, columns));
      payloads[2] = small;
      assertThrows(IllegalArgumentException.class, () -> codec.encode(work, small, columns));
      texts[2] = "b".repeat(300);
      assertThrows(IllegalArgumentException.class, () -> codec.encode(work, out, columns));
    }
  }
}
