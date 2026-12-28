package dev.elide.truffledata.comparison;

import static com.oracle.truffle.api.strings.TruffleString.Encoding.UTF_16;
import static dev.elide.truffledata.comparison.JsonIoComparison.ROWS;
import static dev.elide.truffledata.comparison.JsonIoComparison.measure;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonToken;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.truffledata.comparison.JsonIoComparison.Mode;
import dev.elide.truffledata.json.JsonSession;
import dev.elide.truffledata.tape.TapeDecimals;
import dev.elide.truffledata.tape.TruffleSink;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;

/** Ingest comparisons shared with releases that predate compact serialization. */
@NullMarked
final class JsonIoInput {
  private JsonIoInput() {}

  static void smoke(JsonSession session) {
    for (String name : new String[] {"latin1", "utf16"})
      for (int size : new int[] {16, 256, 4096})
        for (String engine : new String[] {"validate", "bytes", "guest", "guest-reserved"})
          run(session, name + "-" + size, engine, Mode.SMOKE);
    for (String engine : new String[] {"tape", "direct", "jackson"})
      decimals(session, engine, Mode.SMOKE);
    for (byte[] invalid : new byte[][] {{34, -64, -128, 34}, {34, -19, -96, -128, 34}, {91, 49, 44, 93}}) {
      try {
        session.validate(invalid);
        throw new AssertionError("Invalid UTF-8 or JSON accepted");
      } catch (IllegalArgumentException expected) {
        // Same session must still validate the next document.
        session.validate("\"é\"".getBytes(UTF_8));
      }
    }
  }

  // Sizes are UTF-8 bytes including quotes. Both parse engines export a real guest string.
  static void run(JsonSession session, String fixture, String engine, Mode mode) {
    if (fixture.equals("decimal")) {
      decimals(session, engine, mode);
      return;
    }
    boolean latin = fixture.startsWith("latin1-");
    if (!latin && !fixture.startsWith("utf16-")) throw new IllegalArgumentException(fixture);
    int size = Integer.parseInt(fixture.substring(fixture.indexOf('-') + 1));
    boolean reserved = engine.equals("guest-reserved");
    boolean validate = engine.equals("validate"), guest = reserved || engine.equals("guest");
    if (!validate && !guest && !engine.equals("bytes")) throw new IllegalArgumentException(engine);
    var bytes = new byte[ROWS][];
    var text = new TruffleString[ROWS];
    var expected = new String[ROWS];
    var output = new TruffleString[ROWS];
    long checksum = 0;
    for (int i = 0; i < ROWS; i++) {
      String pattern = latin ? "café" : "漢🌎";
      if ((i & 1) != 0) pattern += "\\n";
      int width = pattern.getBytes(UTF_8).length;
      String body = pattern.repeat((size - 3) / width)
          + "x".repeat((size - 3) % width) + (char) ('A' + i % 26);
      String input = "\"" + body + "\"";
      expected[i] = body.replace("\\n", "\n");
      bytes[i] = input.getBytes(UTF_8);
      text[i] = TruffleString.fromJavaStringUncached(input, UTF_16);
      var range = text[i].getCodeRangeUncached(UTF_16);
      if (bytes[i].length != size || latin != (range == TruffleString.CodeRange.LATIN_1))
        throw new AssertionError("Wrong input width");
      checksum += validate ? size : 2L * expected[i].length();
    }
    // A larger document leaves room for worst-case expansion of the next guest string.
    // Grow outside the timer. The companion guest process starts with only this fixture.
    if (reserved) session.validate(("\"" + "x".repeat(3 * size) + "\"").getBytes(UTF_8));
    var keys = new TruffleSink.KeyCache();
    measure(fixture, engine, size * ROWS, checksum, mode, (from, to) -> {
      long sum = 0;
      for (int i = from; i < to; i++) {
        if (validate) {
          session.validate(bytes[i]);
          sum += bytes[i].length;
        } else {
          var sink = new TruffleSink(keys);
          if (guest) dev.elide.truffledata.truffle.TruffleTape.parse(session, text[i], sink);
          else session.parse(bytes[i], sink);
          output[i] = (TruffleString) Objects.requireNonNull(sink.result());
          sum += output[i].byteLength(UTF_16);
        }
      }
      return sum;
    });
    if (!validate)
      for (int i = 0; i < ROWS; i++)
        if (!expected[i].equals(output[i].toJavaStringUncached())) throw new AssertionError(fixture);
  }

  private static void jackson(JsonFactory factory, byte[] input, BigDecimal[] out) {
    try (var parser = factory.createParser(input)) {
      if (parser.nextToken() != JsonToken.START_ARRAY) throw new AssertionError();
      for (int i = 0; i < out.length; i++) {
        if (parser.nextToken() != JsonToken.VALUE_NUMBER_FLOAT) throw new AssertionError();
        out[i] = parser.getDecimalValue();
      }
      if (parser.nextToken() != JsonToken.END_ARRAY || parser.nextToken() != null)
        throw new AssertionError();
    } catch (IOException failure) {
      throw new IllegalArgumentException(failure);
    }
  }

  private static void decimals(JsonSession session, String engine, Mode mode) {
    boolean direct = engine.equals("direct");
    boolean tape = engine.equals("tape") || direct;
    if (!tape && !engine.equals("jackson")) throw new IllegalArgumentException(engine);
    var decimals = new TapeDecimals();
    var factory = new JsonFactory();
    var input = new byte[ROWS][];
    var expected = new BigDecimal[ROWS][16];
    var output = new BigDecimal[ROWS][16];
    int bytes = 0;
    long checksum = 0;
    for (int i = 0; i < ROWS; i++) {
      var tokens = new String[16];
      for (int j = 0; j < tokens.length; j++) {
        tokens[j] = (1 + 16 * i + j) + switch (j % 4) {
          case 0 -> ".00500";
          case 1 -> ".12345678901234567890123456789";
          case 2 -> ".7800e-21";
          default -> ".100e+26";
        };
        expected[i][j] = new BigDecimal(tokens[j]);
        checksum += expected[i][j].scale();
      }
      input[i] = ("[" + String.join(",", tokens) + "]").getBytes(UTF_8);
      bytes += input[i].length;
    }
    measure("decimal", engine, bytes, checksum, mode, (from, to) -> {
      long sum = 0;
      for (int i = from; i < to; i++) {
        var out = output[i];
        if (tape) {
          session.with(input[i], root -> {
            if (direct) {
              decimals.readArray(root, out);
            } else {
              if (root.size() != out.length) throw new AssertionError();
              for (int j = 0; j < out.length; j++)
                out[j] = new BigDecimal(root.element(j).numberText());
            }
            return out;
          });
        } else jackson(factory, input[i], out);
        for (var value : out) sum += value.scale();
      }
      return sum;
    });
    if (!Arrays.deepEquals(expected, output)) throw new AssertionError("Decimal value or scale");
  }
}
