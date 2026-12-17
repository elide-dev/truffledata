package dev.elide.truffledata.json;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;
import dev.elide.truffledata.tape.TapeReader;
import dev.elide.truffledata.tape.TapeFormat;
import dev.elide.truffledata.tape.TapeOwner;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import org.jspecify.annotations.Nullable;

/** Thread-confined owner of a validated JSON index. Closing invalidates every derived view. */
public abstract class JsonMessage extends TapeOwner implements AutoCloseable {
  /** JSON tapes hold no alias nodes: one shared format, without alias tables. */
  static final TapeFormat FORMAT = TapeFormat.of("JSON");
  private static final VarHandle WORD =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
  private static final long ONES = 0x0101010101010101L;
  private static final long LOW = ONES * 0x7f;

  /**
   * Write compact UTF-8 JSON into a caller-owned array, preserving key order, string escapes
   * and the original spelling of every number. Returns the byte count. Supply the input length
   * for a single pass. A smaller destination is checked for exact fit before any write.
   */
  @TruffleBoundary
  public final int writeCompact(byte[] output, int offset) {
    check();
    java.util.Objects.checkFromIndexSize(offset, 0, output.length);
    int available = output.length - offset;
    if (available < tape.inputSize() && compact(null, 0) > available)
      throw new java.nio.BufferOverflowException();
    return compact(output, offset) - offset;
  }

  // The owner retains validated UTF-8. Only whitespace outside quoted strings can disappear.
  // Count unescaped quotes in full words. A backslash or possible whitespace needs the byte
  // path, including the byte following an escape that ends a word.
  private int compact(byte @Nullable [] output, int at) {
    long end = tape.inputSize();
    boolean quoted = false;
    boolean escaped = false;
    for (long i = 0; i < end; ) {
      if (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN && !escaped && i <= end - 8) {
        long word = tape.textWord(false, i, 8);
        long slash = word ^ (ONES * '\\');
        // A byte below 0x21 or a zero lane in 'slash' sets a high bit. Cross-lane borrow
        // can add a false positive here, which only selects the checked single-byte path.
        if ((((word - ONES * 0x21) & ~word | (slash - ONES) & ~slash) & ~LOW) == 0) {
          long q = word ^ (ONES * '"');
          // Carry-free seven-bit addition gives an exact zero-byte mask for parity.
          long quotes = ~(((q & LOW) + LOW) | q | LOW);
          quoted ^= (Long.bitCount(quotes) & 1) != 0;
          if (output != null) WORD.set(output, at, word);
          at = Math.addExact(at, 8);
          i += 8;
          continue;
        }
      }
      byte b = tape.textByte(false, i++);
      if (escaped) escaped = false;
      else if (b == '"') quoted = !quoted;
      else if (b == '\\') escaped = true;
      else if (!quoted && (b & 255) <= 32) continue;
      if (output != null) output[at] = b;
      at = Math.incrementExact(at);
    }
    return at;
  }

  /**
   * The JVM result's release action, run once on close. Native messages store their result
   * address and compact reader fields directly on the owner.
   */
  interface Storage extends Runnable {}

  private @Nullable Assumption alive;

  JsonMessage(TapeReader tape) { super(tape, Thread.currentThread()); }
  JsonMessage() { super(Thread.currentThread()); }
  protected abstract void release();

  static final class Managed extends JsonMessage {
    private final Storage storage;
    Managed(TapeReader tape, Storage storage) { super(tape); this.storage = storage; }
    @Override protected void release() { storage.run(); }
  }

  @Override protected final boolean confined() { return true; }

  @Override protected final boolean aliases() { return false; }

  @Override
  public TapeFormat format() {
    return FORMAT;
  }

  @Override
  @TruffleBoundary
  public Assumption assumption() {
    check();
    if (alive == null) alive = Truffle.getRuntime().createAssumption("JSON message alive");
    return alive;
  }

  @Override
  protected long lexical(long node) {
    if (node < 0 || node >= tape.nodeCount()) throw new IndexOutOfBoundsException("Node index");
    return tape.span(node);
  }

  @Override
  protected byte lexicalByte(long offset) {
    return tape.inputByte(offset);
  }

  @Override
  @TruffleBoundary
  public void close() {
    if (markClosed()) {
      if (alive != null) alive.invalidate();
      release();
    }
  }
}
