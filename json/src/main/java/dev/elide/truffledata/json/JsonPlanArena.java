package dev.elide.truffledata.json;

import dev.elide.truffledata.json.generated.arena.JsonSchemaWriter;
import dev.elide.truffledata.tape.TypedLayout;
import java.util.Arrays;

/** Freezes a trusted layout and JSON's key dispatch data. No document or native address is stored. */
final class JsonPlanArena {
  private JsonPlanArena() {}

  static byte[] freeze(TypedLayout plan) {
    // TypedLayout resolves names but leaves depth and cycle checks to the native plan.
    depth(plan, 0, 1, new int[plan.records.length]);
    var writer = new JsonSchemaWriter();
    // Reserve the complete graph first. Child ordinals can refer forward or back to a record.
    for (int r = 0; r < plan.records.length; r++) writer.reserveRecordPlan();
    for (int r = 0; r < plan.records.length; r++) {
      int first = plan.fieldsOffset[r];
      int count = plan.records[r].size();
      long required = 0;
      long clean = 0;
      var dispatch = new byte[256];
      Arrays.fill(dispatch, (byte) 0xff);
      for (int i = 0; i < count; i++) {
        int row = first + i;
        byte[] key = plan.names[row];
        if ((plan.flags[row] & TypedLayout.FLAG_REQUIRED) != 0) required |= 1L << i;
        if (cleanKey(key)) {
          clean |= 1L << i;
          if (key.length != 0) {
            int second = key.length == 1 ? '"' : key[1];
            int bucket = (31 * key[0] + second) & 255;
            dispatch[bucket] = dispatch[bucket] == (byte) 0xff ? (byte) i : (byte) 0xfe;
          }
        }
        writer.addFieldPlan(
            plan.minimums[row], plan.maximums[row],
            plan.minimumLengths[row], plan.maximumLengths[row],
            key, plan.children[row], (byte) plan.kinds[row], (byte) plan.flags[row],
            (byte) plan.floatBits[row], (byte) plan.lengthUnits[row]);
      }
      writer.putRecordPlan(r, required, clean, first, count, dispatch);
    }
    return writer.finish(0);
  }

  private static int depth(TypedLayout plan, int record, int level, int[] depths) {
    if (level > TypedLayout.MAX_DEPTH) throw new IllegalArgumentException("JSON plan depth");
    if (depths[record] == -1) throw new IllegalArgumentException("Recursive JSON plan");
    if (depths[record] == 0) {
      depths[record] = -1;
      int longest = 1;
      for (int i = 0; i < plan.records[record].size(); i++) {
        int child = plan.children[plan.fieldsOffset[record] + i];
        if (child != TypedLayout.NO_CHILD) {
          longest = Math.max(longest, 1 + depth(plan, child, level + 1, depths));
        }
      }
      depths[record] = longest;
    }
    // A shared record first visited on a shorter path can still exceed the limit here.
    if (level - 1 + depths[record] > TypedLayout.MAX_DEPTH) {
      throw new IllegalArgumentException("JSON plan depth");
    }
    return depths[record];
  }

  // Match typed_plan::prepare_keys and key_shape_cache::key::set. Measure UTF-8 bytes.
  private static boolean cleanKey(byte[] key) {
    if (key.length > 32) return false;
    for (byte b : key) {
      if (Byte.toUnsignedInt(b) < 32 || b == '"' || b == '\\') return false;
    }
    return true;
  }
}
