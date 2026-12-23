import dev.elide.truffledata.toml.Toml;
import dev.elide.truffledata.toml.TomlDocument;
import dev.elide.truffledata.toml.TomlException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Exercises the published TOML jars with the JVM classifier or the linked Native Image archive. */
public final class TomlConsumer {
  public static void main(String[] args) {
    if (args.length == 1) {
      System.setProperty("truffledata.toml.library", Path.of(args[0]).toAbsolutePath().toString());
    }
    var catalog =
        Toml.parse("[libraries]\r\n'example.lib' = { module = 'g:a', version.ref = 'v' }\r\n");
    var library = catalog.root().member("libraries").member("example.lib");
    if (catalog.form(library) != TomlDocument.Form.INLINE
        || catalog.line(library) != 2
        || !library.member("version").member("ref").stringValue().equals("v")) {
      throw new AssertionError("TOML catalog lost the quoted alias or source information");
    }
    var manifest = Map.of("project", Map.of("name", "trüffle", "dependencies", List.of("a>=1")));
    var project = Toml.parse(Toml.write(manifest)).root().member("project");
    if (!project.member("name").stringValue().equals("trüffle")
        || !project.member("dependencies").element(0).stringValue().equals("a>=1")) {
      throw new AssertionError("TOML manifest round-trip failed");
    }
    try {
      Toml.parse("key = 1\nkey = 2\n");
      throw new AssertionError("TOML accepted duplicate keys");
    } catch (TomlException expected) {
      if (expected.line() != 2) throw new AssertionError("Wrong duplicate location", expected);
    }
    System.out.println("Published TOML catalog and manifest checks passed");
  }
}
