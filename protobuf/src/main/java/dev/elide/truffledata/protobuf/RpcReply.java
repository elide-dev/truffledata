package dev.elide.truffledata.protobuf;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import dev.elide.truffledata.ContractViolation;
import dev.elide.truffledata.DataArray;
import java.util.BitSet;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import org.graalvm.polyglot.Value;

/**
 * Host-side snapshot of a guest record or string-keyed dictionary. Never retains a guest handle.
 */
public final class RpcReply {
  private final ProtoRow.Budget budget;
  private final int maxDepth;

  private RpcReply(ProtoPlan plan) {
    budget = new ProtoRow.Budget(plan.limits());
    maxDepth = plan.maxDepth();
  }

  /** Run in the owning context. Missing optional keys use protobuf defaults. */
  @TruffleBoundary
  @SuppressWarnings("TruffleHostInterop") // Explicit host embedding boundary, never a guest node.
  public static ProtoRow snapshot(ProtoPlan plan, Value value) {
    ProtoRow row = new RpcReply(plan).message(plan, value, 1);
    plan.encodedSize(row);
    return row;
  }

  @SuppressWarnings("TruffleHostInterop") // Private traversal of the host's Value.
  private ProtoRow message(ProtoPlan plan, Value value, int depth) {
    if (depth > maxDepth) throw new ContractViolation("RPC reply depth exceeded");
    if (value.isNull()
        || value.isHostObject()
        || value.isString()
        || value.isNumber()
        || value.isBoolean()
        || value.canExecute()
        || value.hasArrayElements()) throw new ContractViolation("Expected RPC reply record");
    budget.cells(plan.size());
    var builder = plan.newBuilder();
    var seen = new BitSet();
    var groups = new HashSet<Integer>();
    if (value.hasHashEntries()) {
      if (value.getHashSize() > plan.size()) throw new ContractViolation("Excess RPC keys");
      var keys = value.getHashKeysIterator();
      while (keys.hasIteratorNextElement()) {
        var key = keys.getIteratorNextElement();
        if (!key.isString()) throw new ContractViolation("Expected string RPC key");
        String name = Objects.requireNonNull(key.asString());
        int i = select(plan, name, seen, groups);
        field(plan, builder, i, value.getHashValue(key), depth);
      }
    } else if (value.hasMembers()) {
      for (String name : value.getMemberKeys()) {
        int i = select(plan, name, seen, groups);
        field(plan, builder, i, value.getMember(name), depth);
      }
    } else throw new ContractViolation("Expected RPC reply object or dictionary");
    return builder.build();
  }

  private static int select(ProtoPlan plan, String name, BitSet seen, Set<Integer> groups) {
    int i = plan.schema().indexOf(name);
    if (i < 0 || seen.get(i)) throw new ContractViolation("Unknown or duplicate RPC field");
    seen.set(i);
    int group = plan.field(i).oneof();
    if (group >= 0 && !groups.add(group))
      throw new ContractViolation("Conflicting RPC oneof fields");
    return i;
  }

  @SuppressWarnings("TruffleHostInterop") // Read each guest field at the host boundary.
  private void field(ProtoPlan plan, ProtoRow.Builder builder, int i, Value value, int depth) {
    if (value == null || value.isNull()) throw new ContractViolation("Null RPC field");
    if (plan.field(i).repeated()) {
      int size = length(value);
      Object[] items = new Object[size];
      for (int j = 0; j < size; j++) items[j] = scalar(plan, i, value.getArrayElement(j), depth);
      builder.set(i, new DataArray(items));
    } else builder.set(i, scalar(plan, i, value, depth));
  }

  @SuppressWarnings("TruffleHostInterop") // Budget guest sequences before host allocation.
  private int length(Value value) {
    if (!value.hasArrayElements() || value.isString())
      throw new ContractViolation("Expected RPC sequence");
    long length = value.getArraySize();
    if (length < 0 || length > Integer.MAX_VALUE)
      throw new ContractViolation("RPC sequence too large");
    budget.cells(length);
    return (int) length;
  }

  @SuppressWarnings("TruffleHostInterop") // Exact guest scalar conversions at the host boundary.
  private Object scalar(ProtoPlan plan, int i, Value value, int depth) {
    switch (plan.field(i).kind()) {
      case MESSAGE, GROUP -> {
        return message(plan.nested(i), value, depth + 1);
      }
      case STRING -> {
        if (value.isString()) {
          String text = Objects.requireNonNull(value.asString());
          budget.bytes(2L * text.length());
          return text;
        }
      }
      case BYTES -> {
        int size = length(value);
        budget.bytes(size);
        byte[] bytes = new byte[size];
        for (int j = 0; j < size; j++) {
          var item = value.getArrayElement(j);
          if (!item.fitsInInt() || (item.asInt() & ~255) != 0)
            throw new ContractViolation("Invalid RPC byte");
          bytes[j] = (byte) item.asInt();
        }
        return DataArray.copyOfBytes(bytes);
      }
      case BOOL -> {
        if (value.isBoolean()) return value.asBoolean();
      }
      case FLOAT, DOUBLE -> {
        if (value.fitsInDouble()) return value.asDouble();
      }
      case UINT64, FIXED64 -> {
        if (value.fitsInBigInteger()) {
          var number = value.asBigInteger();
          if (number.signum() >= 0 && number.bitLength() <= 64)
            return dev.elide.truffledata.Values.normalize(number);
        }
      }
      default -> {
        if (value.fitsInLong()) return value.asLong();
      }
    }
    throw new ContractViolation("Invalid RPC field value");
  }
}
