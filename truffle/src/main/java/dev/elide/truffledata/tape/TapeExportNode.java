package dev.elide.truffledata.tape;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.Node;
import dev.elide.myna.values.ValueTape;
import org.jspecify.annotations.Nullable;

/**
 * Single-pass Truffle node export of a tape subtree into a {@link TapeSink}. Specializes on the
 * exact {@link TapeOwner} and {@link TapeReader} classes so compiled exports neither allocate nor
 * dispatch virtually per node.
 */
public final class TapeExportNode extends Node {
  static final int MAX_DEPTH = TapeExport.MAX_DEPTH;

  private static final long OBJECT_BIT = Long.MIN_VALUE;
  private int maxDepthSeen;
  @CompilationFinal private @Nullable Class<? extends TapeOwner> ownerClass;
  @CompilationFinal private @Nullable Class<? extends TapeReader> readerClass;
  @CompilationFinal private boolean aliases;

  TapeExportNode() {}

  public static TapeExportNode create() {
    return new TapeExportNode();
  }

  /** Diagnostic for tests: deepest container stack any export through this node needed. */
  public int maxDepthSeen() {
    return maxDepthSeen;
  }

  public void execute(TapeValue value, TapeSink sink) {
    TapeOwner owner = value.owner();
    if (ownerClass == null) {
      CompilerDirectives.transferToInterpreterAndInvalidate();
      ownerClass = owner.getClass();
      readerClass = owner.tape.getClass();
      aliases = owner.format().hasAliases();
    }
    Class<? extends TapeOwner> ownerType = java.util.Objects.requireNonNull(ownerClass);
    Class<? extends TapeReader> readerType = java.util.Objects.requireNonNull(readerClass);
    int depth;
    if (owner.getClass() == ownerType && owner.tape.getClass() == readerType) {
      TapeOwner exact = CompilerDirectives.castExact(owner, ownerType);
      TapeReader exactTape = CompilerDirectives.castExact(owner.tape, readerType);
      if (exact.format().hasAliases() != aliases) {
        depth = generic(owner, value.node(), sink);
      } else if (sink instanceof JavaSink javaSink) {
        depth = walk(exact, exactTape, value.node(), null, javaSink, aliases);
      } else {
        depth = walk(exact, exactTape, value.node(), sink, null, aliases);
      }
    } else {
      depth = generic(owner, value.node(), sink);
    }
    if (depth > maxDepthSeen) maxDepthSeen = depth;
  }

  @TruffleBoundary
  private static int generic(TapeOwner owner, long root, TapeSink sink) {
    return TapeExport.walk(owner, root, sink);
  }

  @TruffleBoundary
  private static TapeText newCursor(TapeOwner owner) {
    return owner.allocateCursor();
  }

  @TruffleBoundary
  private static int aliasWalk(TapeOwner owner, long root, TapeSink sink, TapeText text) {
    return AliasExport.walk(owner, root, sink, text);
  }

  @TruffleBoundary
  static long[] growEnds(TapeText text) {
    return text.growEnds();
  }

  @TruffleBoundary
  private static void javaBeginObject(JavaSink sink, long count) {
    sink.beginObject(count);
  }

  @TruffleBoundary
  private static void javaBeginArray(JavaSink sink, long count) {
    sink.beginArray(count);
  }

  @TruffleBoundary
  private static void javaKey(JavaSink sink, TapeText text) {
    sink.key(text);
  }

  @TruffleBoundary
  private static void javaEnd(JavaSink sink) {
    sink.end();
  }

  @TruffleBoundary
  private static void javaNull(JavaSink sink) {
    sink.nullValue();
  }

  @TruffleBoundary
  private static void javaBoolean(JavaSink sink, boolean value) {
    sink.booleanValue(value);
  }

  @TruffleBoundary
  private static void javaLong(JavaSink sink, long value) {
    sink.longValue(value);
  }

  @TruffleBoundary
  private static void javaUnsigned(JavaSink sink, long bits) {
    sink.unsignedValue(bits);
  }

  @TruffleBoundary
  private static void javaDouble(JavaSink sink, double value) {
    sink.doubleValue(value);
  }

  @TruffleBoundary
  private static void javaString(JavaSink sink, TapeText text) {
    sink.stringValue(text);
  }

  @TruffleBoundary
  private static void javaDecimal(JavaSink sink, TapeText token) {
    sink.decimalValue(token);
  }

  private static int walk(
      TapeOwner owner,
      TapeReader tape,
      long root,
      @Nullable TapeSink sink,
      @Nullable JavaSink javaSink,
      boolean aliases) {
    owner.pin();
    TapeText reused = owner.reusableCursor();
    TapeText text = reused != null ? reused : newCursor(owner);
    try {
      if (aliases) {
        return aliasWalk(
            owner,
            root,
            javaSink != null ? javaSink : java.util.Objects.requireNonNull(sink),
            text);
      }
      return loop(owner, tape, root, sink, javaSink, text);
    } finally {
      text.unbind();
      owner.unpin();
    }
  }

  private static long word(TapeReader tape, long index, long count) {
    if (index < 0 || index >= count) throw new IndexOutOfBoundsException("Tape word");
    return tape.readWord(index);
  }

  @TruffleBoundary
  private static long countChildren(TapeReader tape, long cursor) {
    return tape.length(cursor);
  }

  private static int loop(
      TapeOwner owner,
      TapeReader tape,
      long root,
      @Nullable TapeSink sink,
      @Nullable JavaSink javaSink,
      TapeText text) {
    long[] ends = text.ends;
    int depth = 0;
    int deepest = 0;
    boolean expectKey = false;
    long end = tape.next(root);
    long cursor = root;
    long words = tape.nodeCount();
    while (true) {
      while (depth > 0 && cursor == (ends[depth - 1] & ~OBJECT_BIT)) {
        if (javaSink != null) javaEnd(javaSink);
        else java.util.Objects.requireNonNull(sink).end();
        depth--;
        expectKey = depth > 0 && ends[depth - 1] < 0;
      }
      if (cursor >= end) return deepest;
      long word = word(tape, cursor, words);
      if (expectKey) {
        text.bind(cursor, word);
        if (javaSink != null) javaKey(javaSink, text);
        else java.util.Objects.requireNonNull(sink).key(text);
        text.unbind();
        cursor = TapeReader.step(cursor, word);
        expectKey = false;
        continue;
      }
      int tag = TapeReader.valueKind(word);
      if (tag == ValueTape.OBJECT || tag == ValueTape.ARRAY) {
        if (depth == ends.length) {
          if (depth == MAX_DEPTH) {
            CompilerDirectives.transferToInterpreter();
            throw depthLimit(owner);
          }
          ends = growEnds(text);
        }
        int field = TapeReader.field(word);
        long count = field == TapeReader.MAX_COUNT ? countChildren(tape, cursor) : field;
        boolean object = tag == ValueTape.OBJECT;
        if (javaSink != null) {
          if (object) javaBeginObject(javaSink, count);
          else javaBeginArray(javaSink, count);
        } else {
          TapeSink target = java.util.Objects.requireNonNull(sink);
          if (object) target.beginObject(count);
          else target.beginArray(count);
        }
        ends[depth++] = TapeReader.low(word) | (object ? OBJECT_BIT : 0);
        if (depth > deepest) deepest = depth;
        cursor = TapeReader.step(cursor, word);
        expectKey = object;
        continue;
      }
      switch (tag) {
        case ValueTape.NULL -> {
          if (javaSink != null) javaNull(javaSink);
          else java.util.Objects.requireNonNull(sink).nullValue();
        }
        case ValueTape.BOOL -> {
          boolean value = TapeReader.kind(word) == 2;
          if (javaSink != null) javaBoolean(javaSink, value);
          else java.util.Objects.requireNonNull(sink).booleanValue(value);
        }
        case ValueTape.I64 -> {
          long value = word(tape, cursor + 1, words);
          if (javaSink != null) javaLong(javaSink, value);
          else java.util.Objects.requireNonNull(sink).longValue(value);
        }
        case ValueTape.U64 -> {
          long bits = word(tape, cursor + 1, words);
          if (javaSink != null) javaUnsigned(javaSink, bits);
          else java.util.Objects.requireNonNull(sink).unsignedValue(bits);
        }
        case ValueTape.F64 -> {
          double value = Double.longBitsToDouble(word(tape, cursor + 1, words));
          if (javaSink != null) javaDouble(javaSink, value);
          else java.util.Objects.requireNonNull(sink).doubleValue(value);
        }
        case ValueTape.STRING -> {
          text.bind(cursor, word);
          if (javaSink != null) javaString(javaSink, text);
          else java.util.Objects.requireNonNull(sink).stringValue(text);
          text.unbind();
        }
        case ValueTape.DECIMAL -> {
          text.bind(cursor, word);
          if (javaSink != null) javaDecimal(javaSink, text);
          else java.util.Objects.requireNonNull(sink).decimalValue(text);
          text.unbind();
        }
        default -> {
          CompilerDirectives.transferToInterpreter();
          throw unknownKind(owner);
        }
      }
      cursor = TapeReader.step(cursor, word);
      expectKey = depth > 0 && ends[depth - 1] < 0;
    }
  }

  @TruffleBoundary
  private static IllegalStateException depthLimit(TapeOwner owner) {
    return new IllegalStateException(owner.format().name + " export depth limit");
  }

  @TruffleBoundary
  private static IllegalStateException unknownKind(TapeOwner owner) {
    return new IllegalStateException("Unknown " + owner.format().name + " node kind");
  }
}
