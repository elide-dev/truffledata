package dev.elide.truffledata.toml;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** A separate JVM for first-use errors, recovery, and concurrent publication of the binding. */
public final class TomlBindingTest {
  public static void main(String[] args) throws Exception {
    String property = "truffledata.toml.library";
    System.clearProperty(property);
    String text = Toml.write(Map.of("key", 42));
    var missing = assertThrows(IllegalStateException.class, () -> Toml.parse(text));
    assertTrue(missing.getMessage().contains(property));

    System.setProperty(property, args[0]);
    var mismatch = assertThrows(IllegalStateException.class, () -> Toml.parse(text));
    assertTrue(mismatch.getMessage().contains("ABI fingerprint mismatch"));

    System.setProperty(property, args[1]);
    var start = new CountDownLatch(1);
    try (var threads = Executors.newFixedThreadPool(8)) {
      var reads = new ArrayList<Future<Long>>();
      for (int i = 0; i < 8; i++) {
        reads.add(
            threads.submit(() -> {
              start.await();
              return Toml.parse(text).root().member("key").longValue();
            }));
      }
      start.countDown();
      for (var read : reads) assertEquals(42L, read.get().longValue());
    }
    System.clearProperty(property);
    assertEquals(0, Toml.parse(new byte[0]).root().size());
  }
}
