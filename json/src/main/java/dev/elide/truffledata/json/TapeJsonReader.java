package dev.elide.truffledata.json;

import dev.elide.truffledata.tape.TapeValue;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Forward traversal of a borrowed tape subtree, with one iterator per open container. */
final class TapeJsonReader extends JsonReader {
  private abstract static sealed class Frame {
    final @Nullable Frame parent;

    Frame(@Nullable Frame parent) {
      this.parent = parent;
    }
  }

  private static final class ArrayFrame extends Frame {
    final Iterator<TapeValue> elements;

    ArrayFrame(@Nullable Frame parent, TapeValue array) {
      super(parent);
      elements = array.elements().iterator();
    }
  }

  private static final class ObjectFrame extends Frame {
    final Iterator<Map.Entry<TapeValue, TapeValue>> members;

    ObjectFrame(@Nullable Frame parent, TapeValue object) {
      super(parent);
      members = object.members().iterator();
    }
  }

  private @Nullable Frame frame;
  private TapeValue current;
  private @Nullable TapeValue memberValue;
  private Token token;

  TapeJsonReader(TapeValue root) {
    current = root;
    token = valueToken(root);
  }

  private static Token valueToken(TapeValue value) {
    return switch (value.kind()) {
      case OBJECT -> Token.BEGIN_OBJECT;
      case ARRAY -> Token.BEGIN_ARRAY;
      case STRING -> Token.STRING;
      case NUMBER -> Token.NUMBER;
      case BOOLEAN -> Token.BOOLEAN;
      case NULL -> Token.NULL;
    };
  }

  @Override
  public Token peek() {
    // Even a cached token or an empty container must honor the tape's owner and thread checks.
    current.nodeIndex();
    return token;
  }

  @Override
  void consume(Token expected) {
    switch (expected) {
      case BEGIN_OBJECT -> frame = new ObjectFrame(frame, current);
      case BEGIN_ARRAY -> frame = new ArrayFrame(frame, current);
      case END_OBJECT, END_ARRAY -> frame = Objects.requireNonNull(frame).parent;
      case NAME -> {
        current = Objects.requireNonNull(memberValue);
        memberValue = null;
        token = valueToken(current);
        return;
      }
      case STRING, NUMBER, BOOLEAN, NULL, END_DOCUMENT -> {}
    }
    switch (frame) {
      case null -> token = Token.END_DOCUMENT;
      case ArrayFrame array -> {
        if (array.elements.hasNext()) {
          current = array.elements.next();
          token = valueToken(current);
        } else {
          token = Token.END_ARRAY;
        }
      }
      case ObjectFrame object -> {
        if (object.members.hasNext()) {
          var member = object.members.next();
          current = member.getKey();
          memberValue = member.getValue();
          token = Token.NAME;
        } else {
          token = Token.END_OBJECT;
        }
      }
    }
  }

  @Override
  String text() {
    return switch (token) {
      case NAME, STRING -> current.stringValue();
      case NUMBER -> current.numberText();
      default -> throw new IllegalStateException("Expected JSON text, got " + token);
    };
  }

  @Override
  boolean bool() {
    return current.booleanValue();
  }
}
