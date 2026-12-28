package dev.elide.truffledata.comparison.arrow;

import java.util.Random;

/** Deterministic multilingual control used by both stock and Native Image fixtures. */
public final class ArrowLabels {
  private ArrowLabels() {}

  // No shared prefix. Vary the order and width of the UTF-8 sequences within every label.
  public static String varied(int row) {
    var random = new Random(0x71a901L + row);
    var text = new StringBuilder(512).appendCodePoint(0x4e00 + row % 20992);
    for (int i = 0; i < 384; i++) {
      text.appendCodePoint(
          switch (random.nextInt(4)) {
            case 0 -> '!' + random.nextInt(94);
            case 1 -> 0xc0 + random.nextInt(64);
            case 2 -> 0x4e00 + random.nextInt(20992);
            default -> 0x1f600 + random.nextInt(80);
          });
    }
    return text.toString();
  }
}
