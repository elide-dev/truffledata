package dev.elide.truffledata.tape;

import dev.elide.myna.values.ValueTape;

/**
 * Single-pass host export of a tape subtree into a {@link TapeSink}. Iterative traversal with an
 * explicit container stack, one liveness check per export, and one reusable {@link TapeText}
 * cursor; compiled Truffle nodes use {@code TapeExportNode} in {@code truffledata-truffle}.
 */
final class TapeExport {
  /** Open containers the walk can hold: the decoder's depth limit admits 128 levels below root. */
  static final int MAX_DEPTH = 129;

  private static final long OBJECT_BIT = Long.MIN_VALUE;

  private TapeExport() {}

  static int walk(TapeOwner owner, long root, TapeSink sink) {
    return walk(owner, owner.tape, root, sink, owner.format().hasAliases());
  }

  static int walk(TapeOwner owner, TapeReader tape, long root, TapeSink sink, boolean aliases) {
    owner.pin();
    TapeText text = owner.exportCursor();
    try {
      return aliases ? AliasExport.walk(owner, root, sink, text) : loop(owner, tape, root, sink, text);
    } finally {
      text.unbind();
      owner.unpin();
    }
  }

  private static long word(TapeReader tape, long index, long count) {
    if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Tape word");
    return tape.readWord(index);
  }

  private static int loop(
      TapeOwner owner, TapeReader tape, long root, TapeSink sink, TapeText text) {
    long[] ends = text.ends;
    int depth = 0;
    int deepest = 0;
    boolean expectKey = false;
    long end = tape.next(root);
    long cursor = root;
    long words = tape.nodeCount();
    while (true) {
      while (depth > 0 && cursor == (ends[depth - 1] & ~OBJECT_BIT)) {
        sink.end();
        depth--;
        expectKey = depth > 0 && ends[depth - 1] < 0;
      }
      if (cursor >= end) return deepest;
      long word = word(tape, cursor, words);
      if (expectKey) {
        text.bind(cursor, word);
        sink.key(text);
        text.unbind();
        cursor = TapeReader.step(cursor, word);
        expectKey = false;
        continue;
      }
      int tag = TapeReader.valueKind(word);
      if (tag == ValueTape.OBJECT || tag == ValueTape.ARRAY) {
        if (depth == ends.length) {
          if (depth == MAX_DEPTH)
            throw new IllegalStateException(owner.format().name + " export depth limit");
          ends = text.growEnds();
        }
        int field = TapeReader.field(word);
        long count = field == TapeReader.MAX_COUNT ? tape.length(cursor) : field;
        boolean object = tag == ValueTape.OBJECT;
        if (object) sink.beginObject(count);
        else sink.beginArray(count);
        ends[depth++] = TapeReader.low(word) | (object ? OBJECT_BIT : 0);
        if (depth > deepest) deepest = depth;
        cursor = TapeReader.step(cursor, word);
        expectKey = object;
        continue;
      }
      switch (tag) {
        case ValueTape.NULL -> sink.nullValue();
        case ValueTape.BOOL -> sink.booleanValue(TapeReader.kind(word) == 2);
        case ValueTape.I64 -> sink.longValue(word(tape, cursor + 1, words));
        case ValueTape.U64 -> sink.unsignedValue(word(tape, cursor + 1, words));
        case ValueTape.F64 ->
            sink.doubleValue(Double.longBitsToDouble(word(tape, cursor + 1, words)));
        case ValueTape.STRING -> {
          text.bind(cursor, word);
          sink.stringValue(text);
          text.unbind();
        }
        case ValueTape.DECIMAL -> {
          text.bind(cursor, word);
          sink.decimalValue(text);
          text.unbind();
        }
        default -> throw new IllegalStateException("Unknown " + owner.format().name + " node kind");
      }
      cursor = TapeReader.step(cursor, word);
      expectKey = depth > 0 && ends[depth - 1] < 0;
    }
  }
}
