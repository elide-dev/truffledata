package dev.elide.truffledata.tape;

/**
 * A per-document text array (performance plan Task D2): the session's native decode wrote every
 * key and string once, as Latin-1 when all its code points are at most U+00FF and as UTF-16LE
 * otherwise, with one {@code offset << 32 | byte length << 1 | utf16} entry per node. Guest
 * strings built through {@code truffledata-truffle} share the array without a copy (strings of
 * {@value #COPY_BYTES} bytes or more are copied, so one retained string never pins a large
 * document's text). Valid only during the borrowed parse that wrote it.
 */
public abstract class TapeTextArena {
  /** Strings at least this long (in arena bytes) are copied out instead of shared. */
  static final int COPY_BYTES = 64 * 1024;

  byte[] array;
  // A string references the array: the session must not overwrite it.
  boolean shared;

  protected TapeTextArena(byte[] array) {
    this.array = array;
  }

  /** The text array the native decode writes into. */
  protected final byte[] array() {
    return array;
  }

  final byte[] rawArray() {
    return array;
  }

  final long rawEntry(long node) {
    return entry(node);
  }

  final void markShared() {
    shared = true;
  }

  /** Grow before any string shares this document's buffer, after native capacity negotiation. */
  protected final void ensureCapacity(int capacity) {
    if (capacity < 0) throw new IllegalArgumentException("Negative tape text capacity");
    if (shared) throw new IllegalStateException("Tape text buffer already shared");
    if (array.length < capacity) array = new byte[capacity];
  }

  /** Table entry of a string or key node of the borrowed document. */
  protected abstract long entry(long node);
}
