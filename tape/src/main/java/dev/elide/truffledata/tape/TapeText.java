package dev.elide.truffledata.tape;

import dev.elide.myna.values.ValueTape;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.jspecify.annotations.Nullable;

/**
 * Reusable cursor over the key, string or decimal token a {@link TapeSink} event receives. One
 * cursor serves a whole export and is rebound per event, so an export creates no view per string.
 * It is valid only during the event that passed it: afterwards every method throws {@link
 * IllegalStateException}. Call {@link #view()} for a {@link TapeValue} that lives as long as its
 * owner.
 */
public final class TapeText {
  /**
   * Non-ASCII strings at least this long materialize through the tape's bulk path (simdutf on
   * SVM, elide-dev/myna#49); shorter and ASCII strings decode from the cursor's scratch buffer.
   */
  static final int BULK_THRESHOLD = 256;

  private static final int MAX_SCRATCH = 4096;

  private TapeOwner owner;
  private long node = -1;
  private long header;
  long[] ends = new long[8];
  AliasExport.@Nullable State aliasState;
  private byte[] scratch = EMPTY;
  private @Nullable TapeTextArena arena;

  private static final byte[] EMPTY = new byte[0];

  TapeText(TapeOwner owner) {
    this.owner = owner;
  }

  /** Only deep exports need the full stack, and later exports on this cursor reuse it. */
  long[] growEnds() {
    ends = Arrays.copyOf(ends, TapeExport.MAX_DEPTH);
    return ends;
  }

  /** Rebinds a session's cursor to its next borrowed document. */
  void rebind(TapeOwner next) {
    owner = next;
    node = -1;
    header = 0;
  }

  /** Attaches the session's text arena for one borrowed parse, or detaches it (null). */
  void arena(@Nullable TapeTextArena text) {
    arena = text;
  }

  @Nullable TapeTextArena arena() {
    return arena;
  }

  TapeOwner owner() {
    return owner;
  }

  void bind(long next) {
    node = next;
    header = 0;
  }

  /** Binds {@code next} with the header word the caller already loaded from this owner's tape. */
  void bind(long next, long word) {
    node = next;
    header = word;
  }

  void unbind() {
    node = -1;
    header = 0;
  }

  long boundNode() {
    long bound = node;
    if (bound < 0) throw new IllegalStateException("Tape text used outside its sink event");
    owner.check();
    return bound;
  }

  /** Header word of the bound node {@code at} (as returned by {@link #boundNode()}). */
  long boundHeader(long at) {
    long word = header;
    return word != 0 ? word : (header = owner.tape.word(at));
  }

  /** Copies a key or string's decoded bytes given its loaded header; one storage call. */
  void copyBoundText(long at, long word, byte[] output, int offset) {
    int kind = TapeReader.kind(word);
    if (kind == 7 || kind == 6)
      owner.tape.copyText(
          (word & TapeReader.OWNED) != 0,
          TapeReader.low(word),
          output,
          offset,
          TapeReader.field(word));
    else owner.tape.copyStringUtf8(at, output, offset);
  }

  /** Decoded UTF-8 length of a key or string; the token length of a decimal. */
  public int utf8Length() {
    long at = boundNode();
    long word = boundHeader(at);
    int kind = TapeReader.kind(word);
    return kind == 7 || kind == 6
        ? TapeReader.field(word)
        : Math.toIntExact(owner.tape.length(at));
  }

  /** True when every decoded byte is ASCII (from the decoder's side table, no scan). */
  public boolean isAscii() {
    long at = boundNode();
    return (boundHeader(at) & TapeReader.ASCII) != 0;
  }

  /**
   * The decoder's 15-bit FNV-1a hash of a key's decoded bytes (low 15 bits of the 32-bit hash); 0
   * for strings and decimals. Equal keys have equal hashes in every document.
   */
  public int hash() {
    return owner.tape.hash(boundNode()) & 0x7fff;
  }

  boolean inlineWords(long[] words, int offset) {
    long at = boundNode();
    TapeReader tape = owner.tape;
    long w = boundHeader(at);
    int length = TapeReader.field(w);
    if (TapeReader.kind(w) != 7 || length > TapeKey.INLINE_BYTES) return false;
    boolean owned = (w & TapeReader.OWNED) != 0;
    long start = TapeReader.low(w);
    words[offset] = ValueTape.STRING | ((long) length << 32);
    words[offset + 1] = tape.textWord(owned, start, Math.min(8, length));
    words[offset + 2] = tape.textWord(owned, start + 8, Math.max(0, length - 8));
    return true;
  }

  static int inlineHash(long[] words) {
    long hash =
        words[1] ^ Long.rotateLeft(words[2], 29) ^ ((words[0] >>> 32) * 0x9e3779b97f4a7c15L);
    hash = (hash ^ (hash >>> 33)) * 0xc4ceb9fe1a85ec53L;
    return (int) (hash ^ (hash >>> 32));
  }

  /** Decoded text of a key or string, or the exact source token of a decimal. */
  public String toJavaString() {
    long at = boundNode();
    long word = boundHeader(at);
    if (TapeReader.kind(word) != 7) {
      if (TapeReader.valueKind(word) == ValueTape.DECIMAL) return owner.numberText(at);
      word = 0;
    }
    int length = word != 0 ? TapeReader.field(word) : Math.toIntExact(owner.tape.length(at));
    if (length == 0) return "";
    boolean ascii = word != 0 ? (word & TapeReader.ASCII) != 0 : owner.tape.isAscii(at);
    if (!ascii && length >= BULK_THRESHOLD) return owner.tape.stringValue(at);
    byte[] buffer = length <= MAX_SCRATCH ? scratch(length) : new byte[length];
    if (word != 0)
      owner.tape.copyText(
          (word & TapeReader.OWNED) != 0, TapeReader.low(word), buffer, 0, length);
    else owner.tape.copyStringUtf8(at, buffer, 0);
    return new String(
        buffer, 0, length, ascii ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
  }

  private byte[] scratch(int length) {
    byte[] buffer = scratch;
    if (buffer.length < length)
      scratch = buffer = new byte[Math.min(MAX_SCRATCH, Math.max(length, buffer.length * 2))];
    return buffer;
  }

  /** Copies the decoded UTF-8 bytes of a key or string into {@code output}; returns the length. */
  public int copyUtf8(byte[] output, int offset) {
    long at = boundNode();
    long word = boundHeader(at);
    int kind = TapeReader.kind(word);
    if (kind != 7 && kind != 6) return owner.tape.copyStringUtf8(at, output, offset);
    copyBoundText(at, word, output, offset);
    return TapeReader.field(word);
  }

  /** Whether a key or string decodes to exactly {@code utf8}, without materializing it. */
  public boolean utf8Equals(byte[] utf8) {
    return owner.tape.stringEquals(boundNode(), utf8);
  }

  /** A view of the current node that stays valid while its owner is open. */
  public TapeValue view() {
    return new TapeValue(owner, boundNode());
  }
}
