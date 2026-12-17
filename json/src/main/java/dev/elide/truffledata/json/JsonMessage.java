package dev.elide.truffledata.json;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Truffle;
import dev.elide.truffledata.tape.TapeReader;
import dev.elide.truffledata.tape.TapeFormat;
import dev.elide.truffledata.tape.TapeOwner;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/** Thread-confined owner of a validated JSON index. Closing invalidates every derived view. */
public abstract class JsonMessage extends TapeOwner implements AutoCloseable {
  /** JSON tapes hold no alias nodes: one shared format, without alias tables. */
  static final TapeFormat FORMAT = TapeFormat.of("JSON");
  private static final byte[][] LITERALS = {
    "null".getBytes(StandardCharsets.US_ASCII),
    "false".getBytes(StandardCharsets.US_ASCII),
    "true".getBytes(StandardCharsets.US_ASCII)
  };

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
    if (available < tape.inputSize() && compact(0, null, 0) > available)
      throw new java.nio.BufferOverflowException();
    return compact(0, output, offset) - offset;
  }

  // Containers have validated subtree ends. Numbers and strings retain source spans.
  // Keywords are encoded by their kind alone. JSON caps recursion at MAX_DEPTH (128).
  private int compact(long node, byte @Nullable [] output, int at) {
    long word = tape.word(node);
    int kind = TapeReader.kind(word);
    if (kind < LITERALS.length) {
      byte[] literal = LITERALS[kind];
      if (output != null) System.arraycopy(literal, 0, output, at, literal.length);
      return Math.addExact(at, literal.length);
    }
    if (kind < 8) {
      long span = tape.span(node);
      int length = Math.toIntExact(TapeReader.low(span));
      if (output != null) tape.copyText(false, span >>> 32, output, at, length);
      return Math.addExact(at, length);
    }
    boolean object = kind == 9;
    if (output != null) output[at] = (byte) (object ? '{' : '[');
    at = Math.incrementExact(at);
    long first = tape.first(node), end = TapeReader.low(word);
    for (long child = first; child < end; child = tape.next(child)) {
      if (child != first) {
        if (output != null) output[at] = ',';
        at = Math.incrementExact(at);
      }
      if (object) {
        at = compact(child, output, at);
        if (output != null) output[at] = ':';
        at = Math.incrementExact(at);
        child = tape.next(child);
      }
      at = compact(child, output, at);
    }
    if (output != null) output[at] = (byte) (object ? '}' : ']');
    return Math.incrementExact(at);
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
