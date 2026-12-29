package dev.elide.truffledata.json;

import java.util.Objects;
import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.ImageSingletons;
import org.jspecify.annotations.Nullable;

/** A single UTF-8 document for pull parsers. Close on the opening thread, even on early exit. */
public final class JsonInput implements AutoCloseable {
  static final class StaticBackend {}

  private final @Nullable JsonMessage owner;
  private final JsonReader reader;

  private JsonInput(JsonReader reader, @Nullable JsonMessage owner) {
    this.owner = owner;
    this.reader = reader;
  }

  /** Constant-folded by Native Image. A portable image needs no parser archive. */
  public static boolean usesStaticBackend() {
    return ImageInfo.inImageRuntimeCode() && ImageSingletons.contains(StaticBackend.class);
  }

  /** Open a bounded slice with the backend selected at image build time. */
  public static JsonInput open(byte[] bytes, int offset, int length) {
    Objects.checkFromIndexSize(offset, length, bytes.length);
    if (!usesStaticBackend()) return new JsonInput(JsonCodec.reader(bytes, offset, length), null);
    if (offset == 0 && length == bytes.length) return own(JsonSvm.decode(bytes));
    try (JsonSession session = JsonSession.open()) {
      return open(session, bytes, offset, length);
    }
  }

  /** The caller retains the session. The result owns the decoded storage. */
  public static JsonInput open(JsonSession session, byte[] bytes, int offset, int length) {
    return own(session.decode(bytes, offset, length));
  }

  private static JsonInput own(JsonMessage owner) {
    try {
      return new JsonInput(JsonCodec.reader(owner), owner);
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
  }

  public JsonReader reader() {
    return reader;
  }

  @Override
  public void close() {
    if (owner != null) owner.close();
  }
}
