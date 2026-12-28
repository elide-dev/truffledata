package dev.elide.truffledata.arrow;

import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.truffle.TruffleData;
import java.lang.foreign.Arena;
import java.nio.file.Path;
import java.util.List;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.junit.jupiter.api.Test;

/** Exercise real guest languages without exposing any Java methods to either guest. */
final class ArrowGuests {
  @Test
  void readsAndLifetimeWithoutHostAccess() {
    try (var arena = Arena.ofConfined();
        var context =
            Context.newBuilder("js", "python")
                .allowExperimentalOptions(true)
                .allowHostAccess(HostAccess.NONE)
                .build()) {
      var codec = new Arrow(new FfmArrow(Path.of(System.getProperty("arrow.library")), arena));
      byte[] bytes =
          codec.encode(
              ArrowColumn.longs("id", new long[] {42, 8}),
              ArrowColumn.doubles("price", new double[] {2.5, -0.5}),
              ArrowColumn.booleans("active", new boolean[] {true, false}),
              ArrowColumn.strings("title", new String[] {"東京🔥", null}),
              ArrowColumn.binary("blob", new byte[][] {{-1}, {4, 5}}));
      for (String language : List.of("js", "python")) {
        try (var batch = codec.borrow(bytes)) {
          var vars = context.getBindings(language);
          vars.putMember("rows", TruffleData.guest(batch));
          context.eval(
              language,
              language.equals("js")
                  ? "const first = rows[0], blob = first.blob"
                  : "first = rows[0]\nblob = first.blob");
          assertEquals(
              312.5,
              context
                  .eval(language, "rows[0].id + rows[1][0] + blob[0] + rows[1][4][1] + first.price")
                  .asDouble());
          assertTrue(context.eval(language, "first.active").asBoolean());
          assertEquals("東京🔥", context.eval(language, "first.title").asString());
          assertTrue(context.eval(language, "rows[1].title").isNull());
        }
        for (String expression : List.of("first.id", "rows[0]", "blob[0]")) {
          var error =
              assertThrows(PolyglotException.class, () -> context.eval(language, expression));
          assertTrue(error.getMessage().contains("Arrow batch closed"), error::getMessage);
        }
      }
    }
  }
}
