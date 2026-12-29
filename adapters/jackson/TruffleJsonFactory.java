package dev.elide.truffledata.jackson;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.base.ParserBase;
import com.fasterxml.jackson.core.io.IOContext;
import dev.elide.truffledata.json.*;
import java.io.IOException;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Strict single-document String and UTF-8 byte inputs for Jackson 2. Jackson handles streams,
 * decorated inputs and writing. A factory supplied with a session is worker-confined.
 */
@NullMarked
public final class TruffleJsonFactory extends JsonFactory {
  private static final long serialVersionUID = 1L;
  private final @Nullable JsonSession session;

  public TruffleJsonFactory() {
    session = null;
  }

  /** The caller owns the session and must keep it open while creating parsers. */
  public TruffleJsonFactory(JsonSession session) {
    this.session = Objects.requireNonNull(session);
  }

  private TruffleJsonFactory(TruffleJsonFactory source) {
    super(source, null);
    session = source.session;
  }

  @Override
  public TruffleJsonFactory copy() {
    return new TruffleJsonFactory(this);
  }

  @Override
  public JsonParser createParser(String text) throws IOException {
    if (getInputDecorator() != null) return super.createParser(text);
    streamReadConstraints().validateDocumentLength(text.length());
    return new Cursor(
        _createContext(_createContentReference(text), true),
        getParserFeatures(),
        getCodec(),
        JsonCodec.reader(text),
        null);
  }

  @Override
  protected JsonParser _createParser(byte[] data, int offset, int length, IOContext context)
      throws IOException {
    JsonInput input = null;
    try {
      streamReadConstraints().validateDocumentLength(length);
      input =
          session == null
              ? JsonInput.open(data, offset, length)
              : JsonInput.open(session, data, offset, length);
      return new Cursor(context, getParserFeatures(), getCodec(), input.reader(), input);
    } catch (IOException | RuntimeException | Error failure) {
      if (input != null) input.close();
      context.close();
      if (failure instanceof IllegalArgumentException invalid)
        throw new JsonParseException(null, invalid.getMessage(), invalid);
      throw failure;
    }
  }

  /** Borrow a previously parsed document. The caller closes the message after the parser. */
  public JsonParser createParser(JsonMessage message) {
    JsonReader reader = JsonCodec.reader(message);
    return new Cursor(
        _createContext(_createContentReference(message), false),
        getParserFeatures(),
        getCodec(),
        reader,
        null);
  }

  private static final class Cursor extends ParserBase {
    private final JsonReader reader;
    private final @Nullable JsonInput input;
    private @Nullable ObjectCodec codec;

    Cursor(
        IOContext context,
        int features,
        @Nullable ObjectCodec codec,
        JsonReader reader,
        @Nullable JsonInput input) {
      super(context, features);
      this.codec = codec;
      this.reader = reader;
      this.input = input;
    }

    @Override
    public @Nullable ObjectCodec getCodec() {
      return codec;
    }

    @Override
    public void setCodec(@Nullable ObjectCodec codec) {
      this.codec = codec;
    }

    @Override
    protected void _closeInput() {
      if (input != null) input.close();
    }

    @Override
    public String getText() throws IOException {
      return _textBuffer.contentsAsString();
    }

    @Override
    public char[] getTextCharacters() throws IOException {
      return _textBuffer.getTextBuffer();
    }

    @Override
    public int getTextLength() {
      return _textBuffer.size();
    }

    @Override
    public int getTextOffset() {
      return _textBuffer.getTextOffset();
    }

    @Override
    public boolean hasTextCharacters() {
      return _textBuffer.hasTextAsCharacters();
    }

    @SuppressWarnings("deprecation")
    @Override
    public JsonLocation getTokenLocation() {
      return JsonLocation.NA;
    }

    @SuppressWarnings("deprecation")
    @Override
    public JsonLocation getCurrentLocation() {
      return JsonLocation.NA;
    }

    @Override
    public @Nullable JsonToken nextToken() throws IOException {
      if (isClosed()) return null;
      try {
        _binaryValue = null;
        _numTypesValid = NR_UNKNOWN;
        JsonReader.Token token = reader.peek();
        if (token == JsonReader.Token.END_DOCUMENT) {
          close();
          return _updateTokenToNull();
        }
        if (token != JsonReader.Token.END_ARRAY
            && token != JsonReader.Token.END_OBJECT
            && (!_parsingContext.inObject() || token == JsonReader.Token.NAME))
          _parsingContext.expectComma();
        return _updateToken(advance(token));
      } catch (IllegalArgumentException e) {
        throw new JsonParseException(this, e.getMessage(), e);
      }
    }

    private JsonToken advance(JsonReader.Token token) throws IOException {
      switch (token) {
        case BEGIN_OBJECT:
          reader.beginObject();
          createChildObjectContext(-1, -1);
          return literal(JsonToken.START_OBJECT);
        case BEGIN_ARRAY:
          reader.beginArray();
          createChildArrayContext(-1, -1);
          return literal(JsonToken.START_ARRAY);
        case END_OBJECT:
          reader.endObject();
          _parsingContext = _parsingContext.clearAndGetParent();
          return literal(JsonToken.END_OBJECT);
        case END_ARRAY:
          reader.endArray();
          _parsingContext = _parsingContext.clearAndGetParent();
          return literal(JsonToken.END_ARRAY);
        case NAME:
          String name = reader.nextName();
          _streamReadConstraints.validateNameLength(name.length());
          _parsingContext.setCurrentName(name);
          _textBuffer.resetWithString(name);
          return JsonToken.FIELD_NAME;
        case STRING:
          String value = reader.nextString();
          _streamReadConstraints.validateStringLength(value.length());
          _textBuffer.resetWithString(value);
          return JsonToken.VALUE_STRING;
        case NUMBER:
          return number(reader.nextNumber());
        case BOOLEAN:
          return literal(reader.nextBoolean() ? JsonToken.VALUE_TRUE : JsonToken.VALUE_FALSE);
        case NULL:
          reader.nextNull();
          return literal(JsonToken.VALUE_NULL);
        default:
          throw new IllegalStateException("Unexpected token " + token);
      }
    }

    private JsonToken literal(JsonToken token) throws IOException {
      _textBuffer.resetWithString(token.asString());
      return token;
    }

    // ParserBase handles narrowing, overflow, deferred BigInteger and BigDecimal conversion.
    private JsonToken number(String n) throws IOException {
      boolean negative = n.charAt(0) == '-';
      int start = negative ? 1 : 0;
      int dot = n.indexOf('.');
      int exp = n.indexOf('e');
      if (exp < 0) exp = n.indexOf('E');
      int end = exp < 0 ? n.length() : exp;
      int integer = (dot < 0 ? end : dot) - start;
      int fraction = dot < 0 ? 0 : end - dot - 1;
      int exponent = exp < 0 ? 0 : n.length() - exp - 1;
      if (exp >= 0 && (n.charAt(exp + 1) == '+' || n.charAt(exp + 1) == '-')) exponent--;
      JsonToken token = reset(negative, integer, fraction, exponent);
      _textBuffer.resetWithCopy(n, 0, n.length());
      return token;
    }
  }
}
