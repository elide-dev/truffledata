package dev.elide.truffledata.toml;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Construct packets independently of the producer so a matching bug cannot mask a layout change.
 */
final class TomlPacketTest {
  private static final byte[] INPUT = "x='a'".getBytes(StandardCharsets.UTF_8);

  private static byte[] record(int tag) {
    return new byte[] {(byte) tag, 0, 0, 0, 0, 0, 0, 0, 0};
  }

  private static final byte[] TABLE = record(1);
  private static final byte[] END = {7};
  private static final byte[] KEY = {8, 0, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0, 0, 'x'};
  private static final byte[] VALUE = {9, 2, 0, 0, 0, 3, 0, 0, 0, 1, 0, 0, 0, 'a'};

  private static byte[] packet(byte[]... records) {
    var buffer = ByteBuffer.allocate(Arrays.stream(records).mapToInt(r -> r.length).sum());
    for (var record : records) buffer.put(record);
    return buffer.array();
  }

  private static void reject(byte[] bytes) {
    var failure =
        assertThrows(
            IllegalStateException.class, () -> TomlDocument.decode(INPUT, ByteBuffer.wrap(bytes)));
    assertEquals("Malformed native TOML packet", failure.getMessage());
  }

  @Test
  void rejectsTruncationAtEveryByteAndDetachesNativeMemory() {
    var bytes = packet(TABLE, KEY, VALUE, END);
    for (int i = 0; i < bytes.length; i++) reject(Arrays.copyOf(bytes, i));
    var source = ByteBuffer.allocateDirect(bytes.length);
    var doc = TomlDocument.decode(INPUT, source.put(bytes).flip());
    source.clear().put(new byte[bytes.length]);
    assertEquals("a", doc.root().member("x").stringValue());
    assertEquals("'a'", doc.root().member("x").rawText());
  }

  @Test
  void rejectsBrokenStructureAndUntrustedLengths() {
    var huge =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(Integer.MAX_VALUE).array();
    for (var bytes :
        List.of(
            packet(TABLE, KEY, END),
            packet(TABLE, KEY, KEY, END),
            packet(TABLE, VALUE, END),
            packet(TABLE, KEY, VALUE, KEY, VALUE, END),
            packet(TABLE, END, TABLE, END),
            packet(TABLE, KEY, record(5), KEY, END, END),
            packet(TABLE, KEY, record(6), VALUE, END, END),
            packet(TABLE, KEY, record(10), END),
            packet(TABLE, KEY, record(11), END),
            packet(TABLE, KEY, record(255), END),
            packet(TABLE, KEY, record(0), new byte[] {'e'}),
            packet(record(0), new byte[] {(byte) 0xff}),
            packet(TABLE, KEY, record(9), huge, END),
            packet(
                TABLE, KEY, record(9), new byte[] {2, 0, 0, 0, (byte) 0xc1, (byte) 0xbf}, END))) {
      reject(bytes);
    }
    var nested = new byte[0];
    for (int i = 0; i < Toml.MAX_DEPTH; i++) nested = packet(record(5), nested, END);
    TomlDocument.decode(INPUT, ByteBuffer.wrap(packet(TABLE, KEY, nested, END)));
    reject(packet(TABLE, KEY, record(5), nested, END, END));
  }
}
