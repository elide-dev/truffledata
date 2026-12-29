package dev.elide.truffledata.json;

/**
 * Forward-only JSON tokens from {@link JsonCodec}. Names are delivered in order, including
 * duplicates, so a schema can enforce uniqueness after resolving aliases. Consume a single
 * value and call {@link #finish()} to check for trailing input.
 */
public abstract class JsonReader {
  JsonReader() {}

  public enum Token {
    BEGIN_OBJECT,
    END_OBJECT,
    BEGIN_ARRAY,
    END_ARRAY,
    NAME,
    STRING,
    NUMBER,
    BOOLEAN,
    NULL,
    END_DOCUMENT
  }

  /** Inspect the next token without consuming it. */
  public abstract Token peek();

  abstract void consume(Token expected);

  abstract String text();

  abstract boolean bool();

  private void require(Token expected) {
    Token actual = peek();
    if (actual != expected) {
      throw new IllegalArgumentException("Expected " + expected + ", found " + actual);
    }
  }

  private void take(Token expected) {
    require(expected);
    consume(expected);
  }

  public final void beginObject() {
    take(Token.BEGIN_OBJECT);
  }

  public final void endObject() {
    take(Token.END_OBJECT);
  }

  public final void beginArray() {
    take(Token.BEGIN_ARRAY);
  }

  public final void endArray() {
    take(Token.END_ARRAY);
  }

  public final boolean hasNext() {
    return switch (peek()) {
      case END_ARRAY, END_OBJECT, END_DOCUMENT -> false;
      default -> true;
    };
  }

  private String takeText(Token expected) {
    require(expected);
    String value = text();
    consume(expected);
    return value;
  }

  public final String nextName() {
    return takeText(Token.NAME);
  }

  public final String nextString() {
    return takeText(Token.STRING);
  }

  /** Original spelling, including signed zero, scale and exponent. */
  public final String nextNumber() {
    return takeText(Token.NUMBER);
  }

  /** Accept a string or an exact number token, without converting between numeric types. */
  public final String nextScalarText() {
    return peek() == Token.STRING ? nextString() : nextNumber();
  }

  public final boolean nextBoolean() {
    require(Token.BOOLEAN);
    boolean value = bool();
    consume(Token.BOOLEAN);
    return value;
  }

  public final void nextNull() {
    take(Token.NULL);
  }

  /** Consume exactly one value, including nested containers, without building a tree. */
  public final void skipValue() {
    int depth = 0;
    do {
      Token token = peek();
      switch (token) {
        case BEGIN_ARRAY, BEGIN_OBJECT -> depth++;
        case END_ARRAY, END_OBJECT -> {
          if (depth == 0) throw new IllegalArgumentException("Expected a value");
          depth--;
        }
        case NAME -> {
          if (depth == 0) throw new IllegalArgumentException("Expected a value");
        }
        case END_DOCUMENT -> throw new IllegalArgumentException("Expected a value");
        default -> {}
      }
      consume(token);
    } while (depth != 0);
  }

  public final void finish() {
    require(Token.END_DOCUMENT);
  }
}
