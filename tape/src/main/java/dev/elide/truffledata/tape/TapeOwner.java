package dev.elide.truffledata.tape;

import dev.elide.myna.values.ValueTape;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/**
 * Owner of a validated native tape, shared by the JSON and YAML producers. Views read the tape only
 * after {@link #check()}; owners that can close expose a liveness assumption slot for compiled
 * guest reads in {@code truffledata-truffle}. Format modules subclass it for their retained
 * messages; borrowed documents ({@link TapeBorrow}) and snapshots ({@link TapeSnapshot}) are
 * shared.
 */
public abstract class TapeOwner {
  protected final TapeReader tape;
  // Null means unconfined (immutable snapshot). Final fields keep every check inlinable.
  private final @Nullable Thread thread;
  // Exports in progress (>= 0) while open; CLOSED once closed.
  private int pins;
  private static final int CLOSED = Integer.MIN_VALUE;
  // Text cursor and container stack reused by the outermost export on the owning thread; nested
  // and unconfined exports allocate their own.
  private @Nullable TapeText cursor;
  // Optional liveness assumption + invalidation hook installed by truffledata-truffle on demand.
  private @Nullable Object assumption;
  private @Nullable Runnable assumptionInvalidator;

  /** An owner of validated compact storage, confined to thread unless immutable. */
  protected TapeOwner(TapeReader tape, @Nullable Thread thread) {
    this.tape = tape;
    this.thread = thread;
  }

  /** Storage is on this owner; the concrete subtype must implement {@link TapeReader}. */
  protected TapeOwner(@Nullable Thread thread) {
    this.tape = (TapeReader) this;
    this.thread = thread;
  }

  /**
   * Storage hook; fused owners return themselves so compiled reads preserve that identity. Must
   * return {@link #tape} (a fused owner's tape is itself).
   */
  protected TapeReader reader() {
    return tape;
  }

  public final TapeReader tapeReader() {
    check();
    return tape;
  }

  final @Nullable Thread ownerThread() {
    return thread;
  }

  /** Throws when {@code format}'s alias tables (if any) do not cover {@code tape}. */
  protected static TapeFormat checkFormat(TapeReader tape, TapeFormat format) {
    int[] meta = format.meta;
    if (meta != null && meta.length != tape.nodeCount())
      throw new IllegalArgumentException("Alias side table does not cover the tape");
    return format;
  }

  /** Rejects closed or cross-thread access; immutable owners never fail. */
  protected final void check() {
    if (this instanceof TapeSnapshot) return;
    checkThread();
    if (pins < 0) throw new OwnerStateException(this, OwnerStateException.CLOSED);
  }

  /** Exact-class interop sites can fold the confinement policy before their field checks. */
  final void checkSpecialized(boolean confined) {
    if (this instanceof TapeSnapshot) return;
    if (confined && Thread.currentThread() != thread)
      throw new OwnerStateException(this, OwnerStateException.THREAD);
    if (pins < 0) throw new OwnerStateException(this, OwnerStateException.CLOSED);
  }

  /**
   * Whether this owner is confined; concrete retained owners make this a class property. Must
   * equal {@code thread != null} for the owner's thread.
   */
  protected boolean confined() {
    return thread != null;
  }

  /** Thread confinement only; liveness is covered by the assumption at cached sites. */
  protected final void checkThread() {
    if (thread != null && Thread.currentThread() != thread)
      throw new OwnerStateException(this, OwnerStateException.THREAD);
  }

  /** Whether this owner never closes (snapshots and immutable synthetic tapes). */
  protected boolean alwaysValid() {
    return false;
  }

  final boolean isAlwaysValid() {
    return alwaysValid();
  }

  /** Diagnostic label for liveness assumptions bound by {@code truffledata-truffle}. */
  protected String assumptionName() {
    return format().name + " message alive";
  }

  final String assumptionLabel() {
    return assumptionName();
  }

  final @Nullable Object boundAssumption() {
    check();
    return assumption;
  }

  final Object installAssumption(Object created, Runnable invalidator) {
    check();
    if (assumption == null) {
      assumption = created;
      assumptionInvalidator = invalidator;
    }
    return assumption;
  }

  /** The format that produced this owner's tape: its name for messages and any alias tables. */
  public abstract TapeFormat format();

  /** Whether reads need reference provenance; immutable/plain variants make it constant. */
  protected boolean aliases() {
    return format().hasAliases();
  }

  /**
   * The node an alias stands for, or {@code node} itself (always, for formats without aliases).
   * Throws {@link IllegalStateException} when an alias names no node of this tape.
   */
  public final long resolve(long node) {
    TapeFormat format = format();
    int[] meta = format.meta;
    if (meta == null || format.aliasTargets == null) return tape.resolveReference(node);
    return format.alias(meta, node, tape.nodeCount());
  }

  /** Value kind of a node: Myna's checked {@link ValueTape#kindAt}. */
  final int tag(long node) {
    return tape.kindAt(node);
  }

  /** Holds a confined owner open for an export; immutable owners never close and are not counted. */
  final void pin() {
    check();
    if (thread != null) pins++;
  }

  /** Reusable cursor when already allocated for the outermost export on the owning thread. */
  final @Nullable TapeText reusableCursor() {
    TapeText reused = cursor;
    return thread != null && pins == 1 ? reused : null;
  }

  /** Text cursor (and container stack) for an export that already holds a pin. */
  final TapeText exportCursor() {
    TapeText reused = reusableCursor();
    return reused != null ? reused : allocateCursor();
  }

  final TapeText allocateCursor() {
    TapeText fresh = new TapeText(this);
    if (thread != null && pins == 1) cursor = fresh;
    return fresh;
  }

  /** Lends a session's cursor to a borrowed owner, so borrowed exports allocate none. */
  final void adoptCursor(TapeText lent) {
    lent.rebind(this);
    cursor = lent;
  }

  final void unpin() {
    if (thread != null) pins--;
  }

  /** Single-pass export of the whole document; see {@link TapeSink}. */
  public final void export(TapeSink sink) {
    TapeExport.walk(this, 0, sink);
  }

  /** Marks the owner closed; returns false when it already was. */
  protected final boolean markClosed() {
    checkThread();
    if (pins > 0) throw new IllegalStateException(format().name + " message is being exported");
    if (pins < 0) return false;
    pins = CLOSED;
    Runnable invalidator = assumptionInvalidator;
    if (invalidator != null) {
      assumptionInvalidator = null;
      invalidator.run();
    }
    return true;
  }

  /** Packed lexical span (offset {@code << 32 | length} into the retained input), or 0. */
  protected abstract long lexical(long node);

  /** Reads the raw UTF-8 bytes of a lexical span from the retained input region. */
  protected abstract byte lexicalByte(long offset);

  /** Copy a checked extent from the pristine lexical source, which can differ from the tape. */
  void copyLexical(long offset, byte[] destination, int length) {
    for (int i = 0; i < length; i++) destination[i] = lexicalByte(offset + i);
  }

  static long hinted(TapeReader reader, long object, int rank, TapeKey key, boolean aliases) {
    return aliases ? -1 : reader.directoryKey(object, rank, key);
  }

  final long find(long object, TapeKey key, int @Nullable [] rank) {
    long count = tape.length(object);
    long payload = tape.directory(object);
    if (payload != 0) {
      long start = payload - 1;
      if (start > tape.directorySize() || count > tape.directorySize() - start)
        throw new IllegalArgumentException("Invalid directory extent");
      long low = start, high = start + count;
      while (low < high) {
        long mid = (low + high) >>> 1;
        if (Integer.compareUnsigned((int) tape.directoryEntry(mid), key.hash) < 0) low = mid + 1;
        else high = mid;
      }
      long end = tape.next(object);
      for (long entry = low; entry < start + count; entry++) {
        long word = tape.directoryEntry(entry);
        if ((int) word != key.hash) break;
        long k = object + (word >>> 32);
        if (k <= object || k >= end - 1)
          throw new IllegalArgumentException("Invalid directory entry");
        if (tape.keyMatches(k, key)) {
          if (rank != null && entry - start < Integer.MAX_VALUE)
            rank[0] = (int) (entry - start) + 1;
          return tape.next(k);
        }
      }
      return -1;
    }
    long end = tape.next(object);
    for (long k = tape.first(object); k < end; k = tape.next(tape.next(k)))
      if (tape.keyMatches(k, key)) return tape.next(k);
    return -1;
  }

  /** Diagnostic: objects of this owner's tape that carry a native Myna v4 member directory. */
  public final int directories() {
    check();
    int count = 0;
    for (long node = 0; node < tape.nodeCount(); node = tape.step(node))
      if (tape.kindAt(node) == ValueTape.OBJECT && tape.directory(node) != 0) count++;
    return count;
  }

  final String numberText(long node) {
    check();
    if (lexical(node) == 0) return numberFallback(node);
    if (!format().hasAliases()) return lexicalText(node);
    String spelling = lexicalText(node).replace("_", "");
    if (spelling.startsWith("+")) spelling = spelling.substring(1);
    int sign = spelling.startsWith("-") ? 1 : 0;
    if (spelling.length() > sign && spelling.charAt(sign) == '.')
      spelling = spelling.substring(0, sign) + "0" + spelling.substring(sign);
    int point = spelling.indexOf('.');
    if (point >= 0
        && (point + 1 == spelling.length()
            || spelling.charAt(point + 1) == 'e'
            || spelling.charAt(point + 1) == 'E'))
      spelling = spelling.substring(0, point + 1) + "0" + spelling.substring(point + 1);
    if (jsonNumber(spelling)) return spelling;
    return numberFallback(node);
  }

  private String numberFallback(long node) {
    return switch (tape.kindAt(node)) {
      case ValueTape.I64 -> Long.toString(tape.signedValue(node));
      case ValueTape.U64 -> Long.toUnsignedString(tape.unsignedBits(node));
      case ValueTape.F64 -> Double.toString(tape.doubleValue(node));
      case ValueTape.DECIMAL -> tape.decimalText(node);
      default -> throw new IllegalStateException("Not a number");
    };
  }

  private static boolean jsonNumber(String token) {
    int at = token.startsWith("-") ? 1 : 0, length = token.length();
    if (at == length) return false;
    if (token.charAt(at) == '0') at++;
    else {
      if (token.charAt(at) < '1' || token.charAt(at) > '9') return false;
      while (at < length && token.charAt(at) >= '0' && token.charAt(at) <= '9') at++;
    }
    if (at < length && token.charAt(at) == '.') {
      int first = ++at;
      while (at < length && token.charAt(at) >= '0' && token.charAt(at) <= '9') at++;
      if (at == first) return false;
    }
    if (at < length && (token.charAt(at) == 'e' || token.charAt(at) == 'E')) {
      at++;
      if (at < length && (token.charAt(at) == '-' || token.charAt(at) == '+')) at++;
      int first = at;
      while (at < length && token.charAt(at) >= '0' && token.charAt(at) <= '9') at++;
      if (at == first) return false;
    }
    return at == length;
  }

  final String lexicalText(long node) {
    check();
    long span = lexical(node);
    if (span == 0) throw new IllegalStateException(format().name + " node has no lexical text");
    int length = (int) span;
    long offset = span >>> 32;
    byte[] bytes = new byte[length];
    for (int i = 0; i < length; i++) bytes[i] = lexicalByte(offset + i);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  /** Arrays with more elements than this get a child-offset index on first random access. */
  static final int INDEX_THRESHOLD = 8;

  /** Diagnostic: number of arrays indexed for random access within this owner's lifetime. */
  public final int indexedArrays() {
    check();
    var last = lastIndex;
    return last == null ? 0 : last.all.size();
  }

  private static final class ArrayIndex {
    final long array;
    final long[] children;
    final java.util.concurrent.ConcurrentHashMap<Long, long[]> all;

    ArrayIndex(
        long array, long[] children, java.util.concurrent.ConcurrentHashMap<Long, long[]> all) {
      this.array = array;
      this.children = children;
      this.all = all;
    }
  }

  private volatile @Nullable ArrayIndex lastIndex;

  private java.util.concurrent.ConcurrentHashMap<Long, long[]> arrayIndexes() {
    var last = lastIndex;
    if (last != null) return last.all;
    synchronized (this) {
      last = lastIndex;
      if (last == null)
        lastIndex =
            last = new ArrayIndex(-1, new long[0], new java.util.concurrent.ConcurrentHashMap<>());
      return last.all;
    }
  }

  /** Child node offsets of an array, built once and cached while the owner lives. */
  final long[] arrayIndex(long array) {
    ArrayIndex last = lastIndex;
    if (last != null && last.array == array) return last.children;
    var all = arrayIndexes();
    long[] children = buildArrayIndex(all, array);
    lastIndex = new ArrayIndex(array, children, all);
    return children;
  }

  private long[] buildArrayIndex(
      java.util.concurrent.ConcurrentHashMap<Long, long[]> all, long array) {
    return all.computeIfAbsent(
        array,
        key -> {
          long[] built = new long[Math.toIntExact(tape.length(key))];
          long child = built.length == 0 ? -1 : tape.first(key);
          for (int i = 0; i < built.length; i++) {
            built[i] = child;
            child = tape.next(child);
          }
          return built;
        });
  }

  public final TapeValue root() {
    check();
    return new TapeValue(this, 0);
  }

  /** Independently owned immutable copy of the whole document. */
  public TapeSnapshot snapshot() {
    return snapshot(0);
  }

  final TapeSnapshot snapshot(long root) {
    check();
    return TapeSnapshot.copy(this, root);
  }

  /** Detached Myna ABI v4 interchange copy of this document. */
  public final ValueTape toMyna() {
    check();
    return HeapTape.copy(tape, 0).toMyna();
  }
}
