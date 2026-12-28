package dev.elide.truffledata.tape;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.myna.values.ValueTape;

/** Package-private bridge in {@code dev.elide.truffledata.tape} for zero-copy {@link TruffleString} reads. */
public final class TapeTextBridge {
  private TapeTextBridge() {}

  @TruffleBoundary
  public static TruffleString toTruffleString(TapeText text, TruffleString.Encoding encoding) {
    long at = text.boundNode();
    TapeOwner owner = text.owner();
    if (owner.tag(at) == ValueTape.DECIMAL)
      return TruffleString.fromJavaStringUncached(owner.numberText(at), encoding);
    TapeTextArena arena = text.arena();
    if (arena != null) return arenaString(arena, at, encoding);
    long word = text.boundHeader(at);
    int kind = TapeReader.kind(word);
    if ((kind == 7 || kind == 6) && owner.tape instanceof HeapTape heap) {
      int length = TapeReader.field(word);
      if (length == 0) return encoding.getEmpty();
      boolean copy = length >= TapeTextArena.COPY_BYTES;
      TruffleString utf8 =
          TruffleString.fromByteArrayUncached(
              heap.backingBytes((word & TapeReader.OWNED) != 0),
              Math.toIntExact(TapeReader.low(word)),
              length,
              TruffleString.Encoding.UTF_8,
              copy);
      return encoding == TruffleString.Encoding.UTF_8 ? utf8 : utf8.switchEncodingUncached(encoding);
    }
    byte[] bytes = new byte[text.utf8Length()];
    text.copyBoundText(at, word, bytes, 0);
    TruffleString utf8 =
        TruffleString.fromByteArrayUncached(
            bytes, 0, bytes.length, TruffleString.Encoding.UTF_8, false);
    return encoding == TruffleString.Encoding.UTF_8 ? utf8 : utf8.switchEncodingUncached(encoding);
  }

  static TruffleString arenaString(
      TapeTextArena arena, long node, TruffleString.Encoding encoding) {
    long entry = arena.rawEntry(node);
    int offset = (int) (entry >>> 32);
    int length = (int) (entry >>> 1) & 0x7fffffff;
    if (length == 0) return encoding.getEmpty();
    boolean utf16 = (entry & 1) != 0;
    boolean copy = length >= TapeTextArena.COPY_BYTES;
    if (!copy) arena.markShared();
    TruffleString.Encoding stored =
        utf16 ? TruffleString.Encoding.UTF_16 : TruffleString.Encoding.ISO_8859_1;
    TruffleString text =
        TruffleString.fromByteArrayUncached(arena.rawArray(), offset, length, stored, copy);
    return encoding == stored ? text : text.switchEncodingUncached(encoding);
  }

  @TruffleBoundary
  public static TruffleString valueString(TapeValue value, TruffleString.Encoding encoding) {
    TapeOwner owner = value.owner();
    owner.check();
    long node = value.node();
    long word = owner.tape.word(node);
    if (TapeReader.kind(word) != 7)
      throw new IllegalStateException("Not a " + owner.format().name + " string");
    int length = TapeReader.field(word);
    if (length == 0) return encoding.getEmpty();
    if (owner.tape instanceof HeapTape heap) {
      boolean copy = length >= TapeTextArena.COPY_BYTES;
      TruffleString utf8 =
          TruffleString.fromByteArrayUncached(
              heap.backingBytes((word & TapeReader.OWNED) != 0),
              Math.toIntExact(TapeReader.low(word)),
              length,
              TruffleString.Encoding.UTF_8,
              copy);
      return encoding == TruffleString.Encoding.UTF_8 ? utf8 : utf8.switchEncodingUncached(encoding);
    }
    byte[] bytes = new byte[length];
    owner.tape.copyText(
        (word & TapeReader.OWNED) != 0, TapeReader.low(word), bytes, 0, length);
    TruffleString utf8 =
        TruffleString.fromByteArrayUncached(
            bytes, 0, bytes.length, TruffleString.Encoding.UTF_8, false);
    return encoding == TruffleString.Encoding.UTF_8 ? utf8 : utf8.switchEncodingUncached(encoding);
  }

  @TruffleBoundary
  public static TruffleString sliceFromUtf8Input(
      TapeValue value, TruffleString utf8Input, TruffleString.Encoding encoding) {
    TapeOwner owner = value.owner();
    owner.check();
    long node = value.node();
    long word = owner.tape.word(node);
    if (TapeReader.kind(word) != 7)
      throw new IllegalStateException("Not a " + owner.format().name + " string");
    int length = TapeReader.field(word);
    if (length == 0) return encoding.getEmpty();
    if ((word & TapeReader.OWNED) == 0) {
      int offset = Math.toIntExact(TapeReader.low(word));
      TruffleString utf8View = utf8Input.switchEncodingUncached(TruffleString.Encoding.UTF_8);
      TruffleString slice =
          utf8View.substringByteIndexUncached(offset, length, TruffleString.Encoding.UTF_8, true);
      return encoding == TruffleString.Encoding.UTF_8
          ? slice
          : slice.switchEncodingUncached(encoding);
    }
    return valueString(value, encoding);
  }

  @TruffleBoundary
  public static TruffleString sliceFromUtf8Bytes(
      TapeValue value,
      byte[] immutableUtf8,
      int inputOffset,
      TruffleString.Encoding encoding) {
    TapeOwner owner = value.owner();
    owner.check();
    long node = value.node();
    long word = owner.tape.word(node);
    if (TapeReader.kind(word) != 7)
      throw new IllegalStateException("Not a " + owner.format().name + " string");
    int length = TapeReader.field(word);
    if (length == 0) return encoding.getEmpty();
    if ((word & TapeReader.OWNED) == 0) {
      int start = Math.addExact(inputOffset, Math.toIntExact(TapeReader.low(word)));
      java.util.Objects.checkFromIndexSize(start, length, immutableUtf8.length);
      boolean copy = length >= TapeTextArena.COPY_BYTES;
      TruffleString slice =
          TruffleString.fromByteArrayUncached(
              immutableUtf8, start, length, TruffleString.Encoding.UTF_8, copy);
      return encoding == TruffleString.Encoding.UTF_8
          ? slice
          : slice.switchEncodingUncached(encoding);
    }
    return valueString(value, encoding);
  }
}
