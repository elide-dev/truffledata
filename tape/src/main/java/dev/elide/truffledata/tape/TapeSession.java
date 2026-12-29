package dev.elide.truffledata.tape;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * Thread-confined decode context shared by the format sessions ({@code JsonSession} and
 * {@code YamlSession}): one native parser, padded input buffer and arena, reused across documents,
 * so a small document costs no native allocation in steady state.
 *
 * @param <M> the format's retained message type
 */
public abstract class TapeSession<M extends TapeOwner> implements AutoCloseable {
  /** {@link Backend#decode} input encodings; each backend maps them to its native flags. */
  public static final int UTF8 = 0, UTF16 = 1, LATIN1 = 2;

  /** Native stream statuses: no complete document buffered, or finished inside one. */
  public static final int STREAM_EMPTY = 8, STREAM_TRUNCATED = 9;

  /**
   * One runtime's native session calls (static {@code @CFunction} bindings on SVM, FFM bindings on
   * the JVM). Every method runs on the session's thread after the session's own checks.
   */
  public abstract static class Backend<M extends TapeOwner> {
    protected Backend() {}

    /** Whether the next decode will be read by member name; formats may omit optional indexes. */
    protected void directories(boolean enabled) {}

    /**
     * Decodes {@code length} bytes at {@code offset} into the session ({@code encoding}: {@link
     * #UTF8}, {@link #UTF16} or {@link #LATIN1}), and its text arena into {@code text} when given.
     * Throws on failure, leaving the session with no document.
     */
    protected abstract void decode(
        byte[] data, int offset, int length, int encoding, @Nullable TapeTextArena text);

    /** Validates one checked input and leaves no live document. */
    protected void validate(byte[] utf8) {
      decode(utf8, 0, utf8.length, UTF8, null);
      reset();
    }

    /** Decodes {@code length} bytes of a native segment the caller keeps alive for the call. */
    protected abstract void decode(MemorySegment data, long length);

    /**
     * Initial arena size in bytes. {@code asciiUnescaped} is true when the caller proved ASCII
     * UTF-8 input containing no backslash escapes.
     */
    protected long textCapacity(int length, int encoding, boolean asciiUnescaped) {
      return 2L * length + 16;
    }

    /** A text arena over {@code array}, or null when this runtime writes none. */
    protected abstract @Nullable TapeTextArena textArena(byte[] array);

    /** Borrowed owner of the decoded document; the session ends it before its next call. */
    protected abstract TapeBorrow borrow();

    /** Moves the decoded document into an owned message; on failure the session holds none. */
    protected abstract M retain();

    /** Ends the borrowed document (O(1), frees nothing). */
    protected abstract void reset();

    /** Frees the session; retained messages stay valid. */
    protected abstract void release();

    /** Decodes that took a bounded critical path (JVM); 0 elsewhere. */
    protected long criticalDecodes() {
      return 0;
    }

    protected abstract long streamCreate(int maxDocumentBytes, int growth);

    protected abstract int streamFeed(long stream, byte[] data, int offset, int length);

    protected abstract long streamFeed(long stream, MemorySegment data);

    protected abstract void streamFinish(long stream);

    protected abstract int streamNext(long stream);

    protected int streamNext(long stream, boolean byKey) {
      directories(byKey);
      return streamNext(stream);
    }

    protected abstract void streamRelease(long stream);
  }

  private final Thread thread = Thread.currentThread();
  private final String format;
  private final long maxInputBytes;
  private @Nullable Backend<M> backend;
  private @Nullable TapeBorrow borrow;
  private @Nullable TapeText text;
  private @Nullable TapeTextArena arena;
  private @Nullable TapeBorrow streamed;
  private @Nullable TapeStream<M> streamedBy;
  private final List<TapeStream<M>> streams = new ArrayList<>(0);

  protected TapeSession(String format, long maxInputBytes, Backend<M> backend) {
    this.format = Objects.requireNonNull(format);
    this.maxInputBytes = maxInputBytes;
    this.backend = Objects.requireNonNull(backend);
  }

  /** Whether empty input is a document in this format. */
  protected boolean allowsEmptyInput() {
    return false;
  }

  /** Maps a native status to the format's exception; returns normally for status 0. */
  protected abstract void checkStatus(int status);

  /** Confinement, liveness and pin checks; a document lent by a stream stays lent. */
  final Backend<M> guard() {
    if (Thread.currentThread() != thread)
      throw new IllegalStateException(format + " session thread mismatch");
    Backend<M> open = backend;
    if (open == null) throw new IllegalStateException(format + " session closed");
    if (borrow != null) throw new IllegalStateException(format + " session is borrowed");
    return open;
  }

  /** {@link #guard()}, then ends a document lent by a stream: every call overwrites it. */
  protected final Backend<M> check() {
    Backend<M> open = guard();
    endStreamed(open);
    return open;
  }

  /** The format name used in messages. */
  public final String formatName() {
    return format;
  }

  final String format() {
    return format;
  }

  private void endStreamed(Backend<M> open) {
    TapeBorrow lent = streamed;
    if (lent == null) return;
    lent.end();
    streamed = null;
    streamedBy = null;
    open.reset();
  }

  private Backend<M> prepare(
      byte[] data, int offset, int length, int encoding, boolean directories) {
    Backend<M> open = check();
    Objects.checkFromIndexSize(offset, length, data.length);
    if (length == 0 && !allowsEmptyInput())
      throw new IllegalArgumentException("Empty " + format + " input");
    long minimumBytes = encoding == UTF16 ? (length + 1L) / 2 : length;
    if (minimumBytes > maxInputBytes)
      throw new IllegalArgumentException(format + " input limit");
    open.directories(directories);
    return open;
  }

  private Backend<M> decodeInto(byte[] data, int offset, int length) {
    Backend<M> open = prepare(data, offset, length, UTF8, true);
    open.decode(data, offset, length, UTF8, null);
    return open;
  }

  private @Nullable TapeTextArena textArena(
      Backend<M> open, int length, int encoding, boolean asciiUnescaped) {
    long need = open.textCapacity(length, encoding, asciiUnescaped);
    if (need < 0 || need > Integer.MAX_VALUE)
      throw new IllegalArgumentException(format + " input limit");
    TapeTextArena text = arena;
    if (text == null || text.shared || text.array.length < need) {
      text = open.textArena(new byte[(int) need]);
      arena = text;
    }
    return text;
  }

  private TapeBorrow lend(Backend<M> open, @Nullable TapeTextArena shared) {
    TapeBorrow lent = open.borrow();
    TapeText cursor = text;
    if (cursor == null) text = cursor = new TapeText(lent);
    lent.adoptCursor(cursor);
    cursor.arena(shared);
    borrow = lent;
    return lent;
  }

  // ---- Streams ---------------------------------------------------------------------------------

  protected final long createStream(int maxDocumentBytes, int growth) {
    return check().streamCreate(maxDocumentBytes, growth);
  }

  protected final <S extends TapeStream<M>> S register(S stream) {
    streams.add(stream);
    return stream;
  }

  final void exportStreamed(Backend<M> open, TapeSink sink) {
    export(open, null, sink);
  }

  final TapeBorrow lendStreamedOwner(Backend<M> open, TapeStream<M> by) {
    TapeBorrow lent = lend(open, null);
    borrow = null;
    streamed = lent;
    streamedBy = by;
    return lent;
  }

  final TapeValue lendStreamed(Backend<M> open, TapeStream<M> by) {
    return lendStreamedOwner(open, by).root();
  }

  final M retainStreamed(TapeStream<M> by) {
    Backend<M> open = guard();
    TapeBorrow lent = streamed;
    if (lent == null || streamedBy != by)
      throw new IllegalStateException("No " + format + " stream document to retain");
    lent.end();
    streamed = null;
    streamedBy = null;
    return open.retain();
  }

  final void streamClosed(TapeStream<M> stream) {
    streams.remove(stream);
  }

  private void giveBack(Backend<M> open, TapeBorrow lent) {
    borrow = null;
    TapeText cursor = text;
    if (cursor != null) cursor.arena(null);
    try {
      lent.end();
    } finally {
      open.reset();
    }
  }

  private void export(Backend<M> open, @Nullable TapeTextArena shared, TapeSink sink) {
    TapeBorrow lent = lend(open, shared);
    try {
      lent.export(sink);
    } finally {
      giveBack(open, lent);
    }
  }

  /** Decodes {@code utf8} and exports it through {@code sink}; nothing outlives the call. */
  public final void parse(byte[] utf8, TapeSink sink) {
    parse(utf8, 0, utf8.length, sink);
  }

  /** Decodes {@code length} bytes at {@code offset} and exports them through {@code sink}. */
  public final void parse(byte[] utf8, int offset, int length, TapeSink sink) {
    parseEncoded(utf8, offset, length, UTF8, false, sink);
  }

  /**
   * Decodes pre-inspected text storage ({@link #UTF8}, {@link #UTF16} or {@link #LATIN1}) and
   * exports it through {@code sink}; used by {@code TruffleTape.parse} in {@code truffledata-truffle}
   * to avoid copying guest string byte arrays.
   */
  public final void parseEncoded(
      byte[] data,
      int offset,
      int length,
      int encoding,
      boolean asciiUnescaped,
      TapeSink sink) {
    Objects.requireNonNull(sink);
    Objects.checkFromIndexSize(offset, length, data.length);
    boolean share = sink.sharedText();
    Backend<M> open = prepare(data, offset, length, encoding, false);
    TapeTextArena shared = share ? textArena(open, length, encoding, asciiUnescaped) : null;
    open.decode(data, offset, length, encoding, shared);
    export(open, shared, sink);
  }

  /** JVM: decodes {@code length} bytes of a live native segment and exports them through {@code sink}. */
  public final void parse(MemorySegment data, long length, TapeSink sink) {
    Objects.requireNonNull(sink);
    Backend<M> open = check();
    if (length < 0 || (length == 0 && !allowsEmptyInput()))
      throw new IllegalArgumentException("Empty " + format + " input");
    if (length > data.byteSize())
      throw new IllegalArgumentException(format + " length exceeds the segment");
    if (length > maxInputBytes) throw new IllegalArgumentException(format + " input limit");
    open.directories(false);
    open.decode(data, length);
    export(open, null, sink);
  }

  /** Decodes {@code utf8} and applies {@code reader} to its root for the duration of the call. */
  public final <R extends @Nullable Object> R with(byte[] utf8, Function<TapeValue, R> reader) {
    Objects.requireNonNull(reader);
    Backend<M> open = decodeInto(utf8, 0, utf8.length);
    TapeBorrow lent = lend(open, null);
    try {
      return reader.apply(lent.root());
    } finally {
      giveBack(open, lent);
    }
  }

  /** Decodes {@code utf8} into a message that owns its storage and outlives this session. */
  public final M decode(byte[] utf8) {
    return decode(utf8, 0, utf8.length);
  }

  /** Decodes {@code length} bytes at {@code offset} into an independently owned message. */
  public final M decode(byte[] utf8, int offset, int length) {
    return decodeInto(utf8, offset, length).retain();
  }

  /** Validates {@code utf8} under the session's limits and retains nothing. */
  public final void validate(byte[] utf8) {
    prepare(utf8, 0, utf8.length, UTF8, false).validate(utf8);
  }

  /** Diagnostic: decodes that took the JVM's bounded critical path; 0 on SVM. */
  public final long criticalDecodes() {
    return check().criticalDecodes();
  }

  /** Frees the session. Messages it decoded stay valid. Closing during a borrow throws. */
  @Override
  public final void close() {
    if (Thread.currentThread() != thread)
      throw new IllegalStateException(format + " session thread mismatch");
    if (borrow != null) throw new IllegalStateException(format + " session is borrowed");
    Backend<M> open = backend;
    if (open != null) {
      endStreamed(open);
      try {
        if (!streams.isEmpty()) {
          for (TapeStream<M> stream : List.copyOf(streams)) stream.close();
        }
      } finally {
        backend = null;
        open.release();
      }
    }
  }
}
