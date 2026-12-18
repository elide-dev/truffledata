package dev.elide.truffledata.capnp;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Objects;
import org.capnproto.DecodeException;
import org.capnproto.FromPointerReader;
import org.capnproto.MessageReader;
import org.capnproto.ReaderOptions;

/** A typed plan for one unpacked stream frame. Generated readers follow pointers on demand. */
public final class CapnpPlan<R> {
  private final FromPointerReader<R> root;
  private final ReaderOptions limits;

  public CapnpPlan(FromPointerReader<R> root) {
    this(root, ReaderOptions.DEFAULT_READER_OPTIONS);
  }

  public CapnpPlan(FromPointerReader<R> root, ReaderOptions limits) {
    this.root = Objects.requireNonNull(root);
    this.limits = Objects.requireNonNull(limits);
    if (limits.traversalLimitInWords < 0 || limits.nestingLimit < 1)
      throw new IllegalArgumentException("Expected bounded traversal and positive nesting limits");
  }

  /**
   * Borrows exactly the remaining bytes without changing the caller's cursor. The caller keeps the
   * backing bytes immutable and accessible while any generated reader is live. Share the plan
   * across threads and create a reader per traversal (its traversal budget is mutable).
   */
  public R borrow(ByteBuffer frame) {
    ByteBuffer bytes = frame.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
    int start = bytes.position();
    int length = bytes.remaining();
    if (length < 8) throw new DecodeException("Missing segment table");
    int countMinusOne = bytes.getInt(start);
    if (countMinusOne == 0) {
      int words = bytes.getInt(start + 4);
      if (words < 1 || words * 8L != length - 8 || words > limits.traversalLimitInWords)
        throw new DecodeException("Invalid single-segment extent or traversal limit");
      ByteBuffer segment = bytes.slice(start + 8, length - 8).order(ByteOrder.LITTLE_ENDIAN);
      return readRoot(new ByteBuffer[] {segment});
    }
    long count = Integer.toUnsignedLong(countMinusOne) + 1;
    if (count > 512) throw new DecodeException("Too many segments");
    int offset = ((int) count + 2) / 2 * 8;
    if (offset > length || (length - offset) % 8 != 0)
      throw new DecodeException("Incomplete segment table or data");
    if ((length - offset) / 8L > limits.traversalLimitInWords)
      throw new DecodeException("Message exceeds traversal limit");
    ByteBuffer[] segments = new ByteBuffer[(int) count];
    for (int i = 0; i < segments.length; i++) {
      long words = Integer.toUnsignedLong(bytes.getInt(start + 4 + i * 4));
      if ((i == 0 && words == 0) || words > (length - offset) / 8)
        throw new DecodeException("Invalid segment extent");
      int size = (int) (words * 8);
      // Limit capacity as well as limit. A child reader can never reach the next segment.
      segments[i] = bytes.slice(start + offset, size).order(ByteOrder.LITTLE_ENDIAN);
      offset += size;
    }
    if (offset != length) throw new DecodeException("Trailing data after frame");
    return readRoot(segments);
  }

  private R readRoot(ByteBuffer[] segments) {
    var message = new MessageReader(segments, limits);
    try {
      return message.getRoot(root);
    } catch (IndexOutOfBoundsException invalid) {
      // capnproto-java follows far pointers before checking the landing pad bounds.
      var failure = new DecodeException("Root pointer outside the message segments");
      failure.initCause(invalid);
      throw failure;
    }
  }
}
