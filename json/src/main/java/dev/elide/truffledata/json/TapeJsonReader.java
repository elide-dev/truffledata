package dev.elide.truffledata.json;

import dev.elide.truffledata.tape.TapeReader;
import dev.elide.truffledata.tape.TapeValue;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/** One linear walk of a validated JSON tape. Only container end offsets need stacking. */
final class TapeJsonReader extends JsonReader {
  private final TapeValue root;
  private final TapeReader tape;
  private long node;
  private long header;
  private final byte[] scratch = new byte[64];
  private long[] ends = new long[8];
  private int depth;
  private Token token;

  TapeJsonReader(TapeValue root) {
    this.root = root;
    node = root.nodeIndex();
    tape = root.owner().tapeReader();
    token = token(header = tape.word(node));
  }

  private static Token token(long word) {
    return switch (TapeReader.kind(word)) {
      case 0 -> Token.NULL;
      case 1, 2 -> Token.BOOLEAN;
      case 3, 4, 5, 6 -> Token.NUMBER;
      case 7 -> (word & TapeReader.KEY) == 0 ? Token.STRING : Token.NAME;
      case 8 -> Token.BEGIN_ARRAY;
      case 9 -> Token.BEGIN_OBJECT;
      default -> throw new IllegalStateException("Invalid JSON tape");
    };
  }

  @Override
  public Token peek() {
    // Check the owner and borrow even for cached tokens and empty containers.
    root.nodeIndex();
    return token;
  }

  @Override
  void consume(Token expected) {
    switch (expected) {
      case BEGIN_OBJECT, BEGIN_ARRAY -> {
        if (depth == ends.length) ends = Arrays.copyOf(ends, depth * 2);
        long end = tape.next(node);
        ends[depth++] = expected == Token.BEGIN_OBJECT ? -end : end;
        node = tape.first(node);
      }
      case END_OBJECT, END_ARRAY -> depth--;
      default -> node = TapeReader.step(node, header);
    }
    advance();
  }

  private void advance() {
    if (depth == 0) {
      token = Token.END_DOCUMENT;
    } else {
      long end = ends[depth - 1];
      token =
          node == Math.abs(end)
              ? (end < 0 ? Token.END_OBJECT : Token.END_ARRAY)
              : token(header = tape.word(node));
    }
  }

  @Override
  public @Nullable String tryName() {
    if (peek() != Token.NAME) return null;
    Hint h = hint();
    String name =
        h != null && tape.keyMatches(node, h.key) ? hit(h) : remember(tape.stringValue(node));
    node = TapeReader.step(node, header);
    header = tape.word(node);
    token = token(header);
    return name;
  }

  @Override
  public @Nullable String tryString() {
    if (peek() != Token.STRING) return null;
    String value = readString();
    node = TapeReader.step(node, header);
    advance();
    return value;
  }

  @Override
  String text() {
    if (token == Token.NAME) {
      Hint h = hint();
      if (h != null && tape.keyMatches(node, h.key)) return hit(h);
      return remember(tape.stringValue(node));
    }
    if (token == Token.STRING) return readString();
    long span = tape.span(node);
    if (span == 0) throw new IllegalStateException("Missing number token");
    byte[] digits = new byte[(int) span];
    tape.copyText(false, span >>> 32, digits, 0, digits.length);
    return new String(digits, StandardCharsets.US_ASCII);
  }

  private String readString() {
    int length = TapeReader.field(header);
    if (length > scratch.length || (header & TapeReader.ASCII) == 0) return tape.stringValue(node);
    tape.copyText((header & TapeReader.OWNED) != 0, TapeReader.low(header), scratch, 0, length);
    return new String(scratch, 0, length, StandardCharsets.ISO_8859_1);
  }

  @Override
  boolean bool() {
    return tape.booleanValue(node);
  }
}
