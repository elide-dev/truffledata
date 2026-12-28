package dev.elide.truffledata.tape;

/** Immutable, thread-safe, heap-owned tape index. Never closes; reads never touch native memory. */
public class TapeSnapshot extends TapeOwner {
  private final TapeFormat format;
  private final byte @org.jspecify.annotations.Nullable [] lexicalInput;

  private TapeSnapshot(TapeReader tape, TapeFormat format) {
    this(tape, format, null);
  }

  private TapeSnapshot(
      TapeReader tape, TapeFormat format, byte @org.jspecify.annotations.Nullable [] lexicalInput) {
    super(tape, null);
    this.lexicalInput = lexicalInput;
    this.format = checkFormat(tape, format);
  }

  @Override
  protected boolean aliases() {
    return true;
  }

  private static final class Plain extends TapeSnapshot {
    Plain(TapeReader tape, TapeFormat format) {
      super(tape, format);
    }

    @Override
    protected boolean aliases() {
      return false;
    }
  }

  private static TapeSnapshot create(
      TapeReader tape, TapeFormat format, byte @org.jspecify.annotations.Nullable [] source) {
    return format.hasAliases() ? new TapeSnapshot(tape, format, source) : new Plain(tape, format);
  }

  static TapeSnapshot copy(TapeOwner owner, long root) {
    owner.check();
    HeapTape heap = HeapTape.copy(owner.tape, root);
    TapeFormat format = owner.format().slice(root, Math.toIntExact(heap.nodeCount()));
    byte[] source = null;
    if (format.hasAliases()) {
      long inputFirst = 0, extent = 0;
      for (long node = 0; node < heap.nodeCount(); node = heap.step(node)) {
        long span = heap.span(node);
        if (span == 0) continue;
        inputFirst = (owner.lexical(root + node) >>> 32) - (span >>> 32);
        extent = Math.max(extent, (span >>> 32) + (span & 0xffffffffL));
      }
      source = new byte[Math.toIntExact(extent)];
      for (int i = 0; i < source.length; i++) source[i] = owner.lexicalByte(inputFirst + i);
    }
    return create(heap, format, source);
  }

  /** Publish a finished heap tape without another copy or YAML alias interpretation. */
  public static TapeSnapshot of(HeapTape tape, String formatName) {
    return new Plain(tape, TapeFormat.of(formatName));
  }

  /** The producer's per-word metadata for a view into this snapshot. */
  public int metadata(TapeValue value) {
    if (value.owner() != this) throw new IllegalArgumentException("Value belongs to another tape");
    return tape.metadata(value.sourceNode());
  }

  public long nodeCount() {
    long count = 0;
    for (long i = 0; i < tape.nodeCount(); i = tape.step(i)) count++;
    return count;
  }

  @Override
  public TapeFormat format() {
    return format;
  }

  @Override
  protected boolean alwaysValid() {
    return true;
  }

  @Override
  protected long lexical(long node) {
    return tape.span(node);
  }

  @Override
  protected byte lexicalByte(long offset) {
    byte[] source = lexicalInput;
    if (source != null) return source[Math.toIntExact(offset)];
    return tape.inputByte(offset);
  }

  /** A snapshot of a snapshot shares nothing mutable, so the same storage is returned. */
  @Override
  public TapeSnapshot snapshot() {
    return this;
  }
}
