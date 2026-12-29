package dev.elide.truffledata.truffle;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.strings.InternalByteArray;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.myna.values.ValueTape;
import dev.elide.truffledata.tape.*;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Truffle guest helpers for {@code truffledata-tape}: zero-copy {@link TruffleString} reads and
 * parses, liveness {@link Assumption}s, and guest interop views.
 */
public final class TruffleTape {
  private TruffleTape() {}

  /** Projects {@code value} as a scalar-replaceable guest {@code TruffleObject}. */
  public static Object guest(TapeValue value) {
    return TapeTruffleExports.guest(value);
  }

  /**
   * Decodes the next complete document of {@code stream} and returns its root directly as a guest
   * {@code TruffleObject}, or {@code null} when no complete document is buffered.
   */
  public static @Nullable Object next(TapeStream<?> stream) {
    return TapeTruffleExports.nextGuest(stream);
  }

  /** Creates a scoped guest interop view over {@code record} with lazy text slots. */
  public static Object guestView(TypedRecord record) {
    return TypedGuest.of(record);
  }

  /** Liveness assumption of {@code owner}; invalidated when the owner closes. */
  public static Assumption assumption(TapeOwner owner) {
    return TapeTruffleExports.assumption(owner);
  }

  /** Liveness assumption of {@code owner}; invalidated when the owner closes. */
  public static Assumption assumption(TypedOwner owner) {
    return TapeTruffleExports.assumption(owner);
  }

  /** Creates an assumption-cached liveness check node for retained {@link TapeOwner}s. */
  public static TapeTruffleExports.CheckOpenNode createCheckOpenNode() {
    return TapeTruffleExports.CheckOpenNode.create();
  }

  /**
   * Decodes a guest {@link TruffleString} through {@code session} and exports it into {@code sink}
   * without copying the guest string's backing array on the Java side.
   */
  @TruffleBoundary
  public static void parse(TapeSession<?> session, TruffleString text, TapeSink sink) {
    Objects.requireNonNull(session);
    Objects.requireNonNull(sink);
    TruffleString.Encoding stored;
    int encoding;
    boolean ascii = false;
    if (text.isCompatibleToUncached(TruffleString.Encoding.UTF_16)) {
      TruffleString.CodeRange range = text.getCodeRangeUncached(TruffleString.Encoding.UTF_16);
      if (range == TruffleString.CodeRange.ASCII) {
        ascii = true;
        stored = TruffleString.Encoding.UTF_8;
        encoding = TapeSession.UTF8;
      } else if (range == TruffleString.CodeRange.LATIN_1) {
        stored = TruffleString.Encoding.ISO_8859_1;
        encoding = TapeSession.LATIN1;
      } else {
        stored = TruffleString.Encoding.UTF_16;
        encoding = TapeSession.UTF16;
      }
    } else {
      stored = TruffleString.Encoding.UTF_8;
      encoding = TapeSession.UTF8;
    }
    TruffleString view = text.switchEncodingUncached(stored);
    if (encoding == TapeSession.UTF8 && !view.isValidUncached(TruffleString.Encoding.UTF_8))
      throw new IllegalArgumentException("Invalid UTF-8 " + session.formatName() + " input");
    InternalByteArray bytes = view.getInternalByteArrayUncached(stored);
    boolean asciiUnescaped =
        ascii
            && view.byteIndexOfCodePointUncached(
                    '\\', 0, bytes.getLength(), TruffleString.Encoding.UTF_8)
                < 0;
    session.parseEncoded(
        bytes.getArray(), bytes.getOffset(), bytes.getLength(), encoding, asciiUnescaped, sink);
  }

  /**
   * Converts the bound sink text cursor to a {@link TruffleString} in {@code encoding}, sharing
   * the session's per-document text arena without a copy when available.
   */
  @TruffleBoundary
  public static TruffleString toTruffleString(TapeText text, TruffleString.Encoding encoding) {
    return TapeTextBridge.toTruffleString(text, encoding);
  }

  /**
   * Reads a string {@link TapeValue} as a {@link TruffleString} in {@code encoding}. On heap/snapshot
   * tapes, slices the underlying UTF-8 byte array directly with zero copy when shorter than 64 KiB;
   * on native tapes, copies UTF-8 bytes once without creating an intermediate Java {@link String}.
   */
  @TruffleBoundary
  public static TruffleString toTruffleString(TapeValue value, TruffleString.Encoding encoding) {
    return TapeTextBridge.valueString(value, encoding);
  }

  /**
   * Zero-copy slice of an unescaped string {@link TapeValue} from the {@code utf8Input} that was
   * decoded to produce the tape; escaped strings copy their decoded pool bytes once.
   */
  @TruffleBoundary
  public static TruffleString sliceTruffleString(
      TapeValue value, TruffleString utf8Input, TruffleString.Encoding encoding) {
    return TapeTextBridge.sliceFromUtf8Input(value, utf8Input, encoding);
  }

  /**
   * Zero-copy slice of an unescaped string {@link TapeValue} from an immutable UTF-8 {@code byte[]}
   * source buffer starting at {@code inputOffset}; escaped strings copy their decoded pool bytes.
   */
  @TruffleBoundary
  public static TruffleString sliceTruffleString(
      TapeValue value,
      byte[] immutableUtf8,
      int inputOffset,
      TruffleString.Encoding encoding) {
    return TapeTextBridge.sliceFromUtf8Bytes(value, immutableUtf8, inputOffset, encoding);
  }

  /** Reads string field {@code index} of {@code record} as a {@link TruffleString}. */
  @TruffleBoundary
  public static TruffleString toTruffleString(
      TypedRecord record, int index, TruffleString.Encoding encoding) {
    byte[] utf8 = record.utf8Value(index);
    TruffleString str =
        TruffleString.fromByteArrayUncached(utf8, 0, utf8.length, TruffleString.Encoding.UTF_8, false);
    return encoding == TruffleString.Encoding.UTF_8 ? str : str.switchEncodingUncached(encoding);
  }

  /** Reads string element {@code index} of {@code array} as a {@link TruffleString}. */
  @TruffleBoundary
  public static TruffleString toTruffleString(
      TypedArray array, int index, TruffleString.Encoding encoding) {
    byte[] utf8 = array.utf8Value(index);
    TruffleString str =
        TruffleString.fromByteArrayUncached(utf8, 0, utf8.length, TruffleString.Encoding.UTF_8, false);
    return encoding == TruffleString.Encoding.UTF_8 ? str : str.switchEncodingUncached(encoding);
  }
}
