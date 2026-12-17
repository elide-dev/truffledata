package dev.elide.truffledata.tape;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import dev.elide.myna.values.ValueTape;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Reusable host-side member path. For example, {@code new TapeMember("box", "width").longValue(root)}
 * reads a signed integer directly from the tape. Prepare the path once per reader thread.
 *
 * <p>Each hop remembers a directory rank, never a view, owner or address. Every hit rechecks the
 * complete key. A different object layout takes the normal checked lookup path, including alias
 * resolution where the format requires it. The input view must remain live for the call.
 */
public final class TapeMember {
  private final TapeKey[] keys;
  private final int[][] hints;

  /** One prepared key. */
  public TapeMember(TapeKey key) {
    keys = new TapeKey[] {Objects.requireNonNull(key)};
    hints = new int[1][1];
  }

  /** One or more object member names, in order from the supplied view to the leaf. */
  @TruffleBoundary
  public TapeMember(String name, String... nested) {
    keys = new TapeKey[nested.length + 1];
    keys[0] = TapeKey.of(name);
    for (int i = 0; i < nested.length; i++) keys[i + 1] = TapeKey.of(nested[i]);
    hints = new int[keys.length][1];
  }

  private long find(TapeValue value) {
    TapeOwner owner = value.owner();
    owner.check();
    long node = value.node();
    for (int i = 0; i < keys.length; i++) {
      long next = TapeValue.memberNode(owner, node, keys[i], hints[i]);
      if (next < 0) throw lookupFailure(owner, node);
      node = next;
    }
    return node;
  }

  @TruffleBoundary
  private static RuntimeException lookupFailure(TapeOwner owner, long node) {
    if (owner.tag(node) != ValueTape.OBJECT)
      return new IllegalStateException("Not a " + owner.format().name + " object");
    return new NoSuchElementException("Missing " + owner.format().name + " member");
  }

  /** Exact signed 64-bit node. No conversion from floating point or unsigned integers. */
  public long longValue(TapeValue value) {
    return value.owner().tape.signedValue(find(value));
  }

  /** Exact binary64 node. No widening from integer nodes. */
  public double doubleValue(TapeValue value) {
    return value.owner().tape.doubleValue(find(value));
  }

  public boolean booleanValue(TapeValue value) {
    return value.owner().tape.booleanValue(find(value));
  }

  /** Logical kind, including explicit null. A missing member throws. */
  public TapeValue.Kind kind(TapeValue value) {
    return TapeValue.kindOf(value.owner().tag(find(value)));
  }

  /** Child count of an array or object. */
  public long size(TapeValue value) {
    long node = find(value);
    TapeOwner owner = value.owner();
    int tag = owner.tag(node);
    if (tag != ValueTape.ARRAY && tag != ValueTape.OBJECT)
      throw new IllegalStateException("Expected an array or object");
    return owner.tape.length(node);
  }
}
