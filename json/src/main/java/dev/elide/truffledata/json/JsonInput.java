package dev.elide.truffledata.json;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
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

  /**
   * A bounded projection learned from one validated native document. Retains only structure and
   * field names, never the original text, values or tape.
   */
  public static final class Layout {
    private final JsonReader.Token[] tokens;
    private final String[] names;
    private final byte[][] prefixes;
    private final boolean[] booleans;
    private static final byte[] TRUE = "true".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] FALSE = "false".getBytes(StandardCharsets.US_ASCII);

    private Layout(
        JsonReader.Token[] tokens, String[] names, byte[][] prefixes, boolean[] booleans) {
      this.booleans = booleans;
      this.tokens = tokens;
      this.names = names;
      this.prefixes = prefixes;
    }

    /** Check every byte, leaving all non-matches to the regular decoder. */
    public @Nullable JsonReader match(byte[] input, int offset, int length) {
      Objects.checkFromIndexSize(offset, length, input.length);
      // At most 512 tokens from a depth-checked native parse. Only string
      // lengths and boolean values can change. The input copy prevents a caller
      // from changing a checked byte before its string is materialized.
      if (length > 16384) return null;
      byte[] data = Arrays.copyOfRange(input, offset, offset + length);
      String[] values = new String[prefixes.length - 1];
      int pos = 0;
      for (int i = 0; i < prefixes.length; i++) {
        byte[] prefix = prefixes[i];
        if (length - pos < prefix.length
            || !Arrays.equals(data, pos, pos + prefix.length, prefix, 0, prefix.length))
          return null;
        pos += prefix.length;
        if (i == values.length) break;
        if (booleans[i]) {
          if (pos == length) return null;
          boolean truth = data[pos] == 't';
          byte[] expected = truth ? TRUE : FALSE;
          if (length - pos < expected.length
              || !Arrays.equals(data, pos, pos + expected.length, expected, 0, expected.length))
            return null;
          pos += expected.length;
          values[i] = truth ? "true" : "false";
          continue;
        }
        int start = pos;
        while (pos < length && data[pos] != 34) {
          if (data[pos] < 32 || data[pos] == 92) return null;
          pos++;
        }
        if (pos == length) return null;
        values[i] = new String(data, start, pos - start, StandardCharsets.ISO_8859_1);
        pos++;
      }
      return pos == length ? new Projected(this, values) : null;
    }
  }

  private static final class Projected extends JsonReader {
    private final Layout layout;
    private final String[] values;
    private int index, field, value;

    Projected(Layout layout, String[] values) {
      this.layout = layout;
      this.values = values;
    }

    @Override
    public Token peek() {
      return layout.tokens[index];
    }

    @Override
    void consume(Token expected) {
      index++;
      if (expected == Token.NAME) field++;
      if (expected == Token.STRING || expected == Token.BOOLEAN) value++;
    }

    @Override
    public @Nullable String tryName() {
      if (peek() != Token.NAME) return null;
      index++;
      return layout.names[field++];
    }

    @Override
    public @Nullable String tryString() {
      if (peek() != Token.STRING) return null;
      index++;
      return values[value++];
    }

    @Override
    String text() {
      return peek() == Token.NAME ? layout.names[field] : values[value];
    }

    @Override
    boolean bool() {
      return Boolean.parseBoolean(values[value]);
    }
  }

  /**
   * Specialize small records with string and boolean leaves. The grammar comes from the tape, not
   * from a scan of unvalidated source bytes.
   */
  public @Nullable Layout layout() {
    if (owner == null) return null;
    JsonReader source = JsonCodec.reader(owner);
    JsonReader.Token[] tokens = new JsonReader.Token[512];
    String[] names = new String[256];
    byte[][] prefixes = new byte[257][];
    boolean[] booleans = new boolean[256];
    StringBuilder part = new StringBuilder();
    int n = 0, f = 0, v = 0;
    boolean comma = false;
    while (n < tokens.length && f < names.length && v < 256) {
      JsonReader.Token token = source.peek();
      tokens[n++] = token;
      switch (token) {
        case BEGIN_OBJECT -> {
          source.beginObject();
          part.append('{');
          comma = false;
        }
        case END_OBJECT -> {
          source.endObject();
          part.append('}');
          comma = true;
        }
        case NAME -> {
          String name = source.nextName();
          if (name.length() > 32) return null;
          for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 32 || c > 126 || c == 34 || c == 92) return null;
          }
          if (comma) part.append(',');
          names[f++] = name;
          part.append('"').append(name).append('"').append(':');
        }
        case BOOLEAN, STRING -> {
          booleans[v] = token == JsonReader.Token.BOOLEAN;
          if (!booleans[v]) part.append('"');
          source.skipValue();
          prefixes[v++] = part.toString().getBytes(StandardCharsets.US_ASCII);
          part.setLength(0);
          comma = true;
        }
        case END_DOCUMENT -> {
          prefixes[v] = part.toString().getBytes(StandardCharsets.US_ASCII);
          return new Layout(
              Arrays.copyOf(tokens, n),
              Arrays.copyOf(names, f),
              Arrays.copyOf(prefixes, v + 1),
              Arrays.copyOf(booleans, v));
        }
        default -> {
          return null;
        }
      }
    }
    return null;
  }

  public JsonReader reader() {
    return reader;
  }

  @Override
  public void close() {
    if (owner != null) owner.close();
  }
}
