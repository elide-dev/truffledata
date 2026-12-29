package dev.elide.truffledata.protobuf;

import static dev.elide.truffledata.protobuf.SlabFormat.*;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.Idempotent;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.library.CachedLibrary;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import com.oracle.truffle.api.strings.TruffleString;
import dev.elide.truffledata.*;
import org.jspecify.annotations.Nullable;

/** Default {@link DataLibrary} exports and bound accessors for {@code truffledata-protobuf-runtime}. */
public final class ProtoTruffleExports {
  private ProtoTruffleExports() {}

  public static Accessor protoAccessor(ProtoRow row, int ordinal) {
    Object rowStorage = row.storage;
    ProtoPlan plan = row.plan();
    return row.schema()
        .attachment(
            ProtoRow.class,
            ordinal,
            i ->
                new ProtoRowAccessor(
                    plan,
                    i,
                    plan.compactScalars ? null : Accessor.of((AbstractRow) rowStorage, i)));
  }

  public static Accessor slabAccessor(SlabRow row, int ordinal) {
    return row.layout.attachment(
        row.type, ordinal, i -> new SlabRowAccessor(row.layout, row.type, i));
  }

  public static Accessor generatedAccessor(GeneratedMessage row, int ordinal) {
    Class<? extends GeneratedMessage> type = row.getClass();
    return row.schema()
        .attachment(type, ordinal, i -> new GeneratedMessageAccessor(type, row.plan(), i));
  }

  @Idempotent
  public static boolean isSlabArray(Class<?> type) {
    return type == SlabArray.class;
  }

  @Idempotent
  public static boolean isSlabBytes(Class<?> type) {
    return type == SlabBytes.class;
  }

  public static int slabArraySize(OwnedArray raw) {
    return CompilerDirectives.castExact(raw, SlabArray.class).size();
  }

  public static int slabBytesSize(OwnedArray raw) {
    return CompilerDirectives.castExact(raw, SlabBytes.class).size();
  }

  public static Object readSlabBytes(OwnedArray raw, int index) {
    return CompilerDirectives.castExact(raw, SlabBytes.class).get(index);
  }

  public static final class TextFactory implements GeneratedInput.TextFactory {
    @Override
    public String create(char[] chars) {
      return TruffleString.fromCharArrayUTF16Uncached(chars, 0, chars.length).toJavaStringUncached();
    }
  }

  public static final class SlabBoundary implements SlabMessage.Boundary {
    public SlabBoundary() {}

    @Override
    @TruffleBoundary
    public SlabRow createRow(
        SlabMessage owner, int type, int record, boolean expanded, int handle) {
      return owner.createRowDirect(type, record, expanded, handle);
    }

    @Override
    @TruffleBoundary
    public String createText(SlabMessage owner, int header, int handle) {
      return owner.createTextDirect(header, handle);
    }

    @Override
    @TruffleBoundary
    public OwnedArray createBlob(SlabMessage owner, int header, int handle) {
      return owner.createBlobDirect(header, handle);
    }

    @Override
    @TruffleBoundary
    public OwnedArray createArray(
        SlabMessage owner, int type, int ordinal, int list, boolean expanded) {
      return owner.createArrayDirect(type, ordinal, list, expanded);
    }

    @Override
    @TruffleBoundary
    public Object createUnsigned(SlabMessage owner, int at, long bits) {
      return owner.createUnsignedDirect(at, bits);
    }
  }

  @TruffleBoundary
  private static Object readSlabArraySlow(SlabArray array, int index) {
    return array.get(index);
  }

  @TruffleBoundary
  private static ContractViolation slabArrayOmitted() {
    return SlabMessage.omitted();
  }

  public static Object readSlabArray(OwnedArray raw, int index) {
    SlabArray array = CompilerDirectives.castExact(raw, SlabArray.class);
    java.util.Objects.checkIndex(index, array.count);
    if (array.omitted) throw slabArrayOmitted();
    byte[] slab = array.owner.bytes;
    int at = listElement(array.list, array.width, index);
    return switch (array.category) {
      case SlabArray.INT -> (long) getInt(slab, at);
      case SlabArray.UINT32 -> getInt(slab, at) & 0xffffffffL;
      case SlabArray.LONG -> SlabFormat.getLong(slab, at);
      case SlabArray.FLOAT -> (double) Float.intBitsToFloat(getInt(slab, at));
      case SlabArray.DOUBLE -> Double.longBitsToDouble(SlabFormat.getLong(slab, at));
      case SlabArray.BOOL -> getUnsignedByte(slab, at) != 0;
      case SlabArray.MESSAGE -> {
        int record = getInt(slab, at);
        if (record >= 0) {
          Object cached = array.owner.cachedHandle(handle(slab, record));
          if (cached != null) yield cached;
        }
        yield readSlabArraySlow(array, index);
      }
      case SlabArray.STRING, SlabArray.BYTES -> {
        int header = getInt(slab, at);
        Object cached = array.owner.cachedHandle(stringHandle(slab, header));
        yield cached != null ? cached : readSlabArraySlow(array, index);
      }
      default -> {
        Object cached = array.owner.cachedView(-(long) at);
        yield cached != null ? cached : readSlabArraySlow(array, index);
      }
    };
  }

  static final class ProtoRowAccessor extends Accessor {
    private final ProtoPlan plan;
    private final @Nullable Accessor stored;

    ProtoRowAccessor(ProtoPlan plan, int ordinal, @Nullable Accessor stored) {
      super(plan.schema(), ordinal, ProtoRow.class);
      this.plan = plan;
      this.stored = stored;
    }

    @Override
    public boolean accepts(Object row) {
      return row instanceof ProtoRow r && r.plan() == plan;
    }

    private ProtoRow row(Object row) {
      if (row instanceof ProtoRow r && r.plan() == plan) return r;
      throw mismatch();
    }

    private ProtoRow trusted(Object row) {
      assertAccepted(row);
      return (ProtoRow) row;
    }

    @Override
    public Object read(Object row) {
      var r = row(row);
      return stored == null ? r.boxedScalar(ordinal()) : stored.read(r.storage);
    }

    @Override
    public boolean present(Object row) {
      var r = row(row);
      return stored == null || stored.present(r.storage);
    }

    @Override
    public long readLong(Object row) throws UnexpectedResultException {
      return longOf(row(row));
    }

    @Override
    protected long readLongBound(Object row) throws UnexpectedResultException {
      return longOf(trusted(row));
    }

    private long longOf(ProtoRow r) throws UnexpectedResultException {
      return stored == null ? r.scalarUnchecked(ordinal()) : stored.readLong(r.storage);
    }

    @Override
    public double readDouble(Object row) throws UnexpectedResultException {
      return doubleOf(row(row));
    }

    @Override
    protected double readDoubleBound(Object row) throws UnexpectedResultException {
      return doubleOf(trusted(row));
    }

    private double doubleOf(ProtoRow r) throws UnexpectedResultException {
      if (stored == null) throw new UnexpectedResultException(r.scalarUnchecked(ordinal()));
      return stored.readDouble(r.storage);
    }

    @Override
    public boolean readBoolean(Object row) throws UnexpectedResultException {
      return booleanOf(row(row));
    }

    @Override
    protected boolean readBooleanBound(Object row) throws UnexpectedResultException {
      return booleanOf(trusted(row));
    }

    private boolean booleanOf(ProtoRow r) throws UnexpectedResultException {
      if (stored == null) throw new UnexpectedResultException(r.scalarUnchecked(ordinal()));
      return stored.readBoolean(r.storage);
    }

    @Override
    public int length(Object row) {
      return lengthIn(row(row));
    }

    @Override
    protected int lengthBound(Object row) {
      return lengthIn(trusted(row));
    }

    private int lengthIn(ProtoRow r) {
      return stored == null ? lengthOf(r.boxedScalar(ordinal())) : stored.length(r.storage);
    }
  }

  static final class SlabRowAccessor extends Accessor {
    private final Layout layout;
    private final int type;
    private final int offset;
    private final ProtoPlan.FieldPlan planField;

    SlabRowAccessor(Layout layout, int type, int ordinal) {
      super(layout.plan(type).schema(), ordinal);
      this.layout = layout;
      this.type = type;
      offset = layout.slot(type, ordinal);
      planField = layout.plan(type).field(ordinal);
    }

    @Override
    public boolean accepts(Object row) {
      return row instanceof SlabRow r && r.layout == layout && r.type == type;
    }

    private SlabRow row(Object value) {
      if (value instanceof SlabRow r && r.layout == layout && r.type == type) return r;
      throw mismatch();
    }

    private SlabRow trusted(Object value) {
      assertAccepted(value);
      return (SlabRow) value;
    }

    @TruffleBoundary
    private static Object readSlab(SlabRow r, int ordinal) {
      return r.get(ordinal);
    }

    @Override
    public Object read(Object value) {
      return readSlab(row(value), ordinal());
    }

    private boolean has(SlabRow row) {
      return SlabFormat.present(row.owner.bytes, row.record, ordinal());
    }

    @Override
    public long readLong(Object value) throws UnexpectedResultException {
      return longOf(row(value));
    }

    @Override
    protected long readLongBound(Object value) throws UnexpectedResultException {
      return longOf(trusted(value));
    }

    private long longOf(SlabRow r) throws UnexpectedResultException {
      r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated()) throw new UnexpectedResultException(readSlab(r, ordinal()));
      if (!has(r) && planField.defaultValue() instanceof Long n) return n;
      int at = r.record + offset;
      return switch (planField.kind()) {
        case INT32, SINT32, SFIXED32, ENUM -> getInt(r.owner.bytes, at);
        case UINT32, FIXED32 -> Integer.toUnsignedLong(getInt(r.owner.bytes, at));
        case INT64, SINT64, SFIXED64 -> SlabFormat.getLong(r.owner.bytes, at);
        default -> throw new UnexpectedResultException(readSlab(r, ordinal()));
      };
    }

    @Override
    public double readDouble(Object value) throws UnexpectedResultException {
      return doubleOf(row(value));
    }

    @Override
    protected double readDoubleBound(Object value) throws UnexpectedResultException {
      return doubleOf(trusted(value));
    }

    private double doubleOf(SlabRow r) throws UnexpectedResultException {
      r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated()) throw new UnexpectedResultException(readSlab(r, ordinal()));
      if (!has(r) && planField.defaultValue() instanceof Double n) return n;
      int at = r.record + offset;
      return switch (planField.kind()) {
        case FLOAT -> (double) Float.intBitsToFloat(getInt(r.owner.bytes, at));
        case DOUBLE -> Double.longBitsToDouble(SlabFormat.getLong(r.owner.bytes, at));
        default -> throw new UnexpectedResultException(readSlab(r, ordinal()));
      };
    }

    @Override
    public boolean readBoolean(Object value) throws UnexpectedResultException {
      return booleanOf(row(value));
    }

    @Override
    protected boolean readBooleanBound(Object value) throws UnexpectedResultException {
      return booleanOf(trusted(value));
    }

    private boolean booleanOf(SlabRow r) throws UnexpectedResultException {
      r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated() || planField.kind() != ProtoPlan.Kind.BOOL)
        throw new UnexpectedResultException(readSlab(r, ordinal()));
      return has(r)
          ? getInt(r.owner.bytes, r.record + offset) != 0
          : (Boolean) planField.defaultValue();
    }

    @Override
    public int length(Object value) {
      return lengthIn(row(value));
    }

    @Override
    protected int lengthBound(Object value) {
      return lengthIn(trusted(value));
    }

    private int lengthIn(SlabRow r) {
      if (!planField.repeated()) r.owner.requireValue(type, ordinal(), r.expanded);
      if (planField.repeated())
        return arrayLength(
            has(r) ? listCount(r.owner.bytes, getInt(r.owner.bytes, r.record + offset)) : 0);
      if (planField.kind() == ProtoPlan.Kind.BYTES)
        return arrayLength(
            has(r)
                ? SlabFormat.stringLength(r.owner.bytes, getInt(r.owner.bytes, r.record + offset))
                : ((DataArray) planField.defaultValue()).size());
      var bounds = field().constraints().length();
      if (planField.kind() == ProtoPlan.Kind.STRING && bounds == null)
        return has(r)
            ? utf16Length(r.owner.bytes, getInt(r.owner.bytes, r.record + offset))
            : ((String) planField.defaultValue()).length();
      return lengthOf(readSlab(r, ordinal()));
    }
  }

  static final class GeneratedMessageAccessor extends Accessor {
    private final Class<? extends GeneratedMessage> type;
    private final boolean int64;
    private final boolean float64;
    private final boolean flag;

    GeneratedMessageAccessor(
        Class<? extends GeneratedMessage> type, ProtoPlan plan, int ordinal) {
      super(plan.schema(), ordinal, type);
      this.type = type;
      var kind = field().kind();
      int64 = kind == Field.Kind.INT64;
      float64 = kind == Field.Kind.FLOAT64;
      flag = kind == Field.Kind.BOOLEAN;
    }

    @Override
    public boolean accepts(Object row) {
      return row.getClass() == type && ((GeneratedMessage) row).schema() == schema();
    }

    private GeneratedMessage message(Object row) {
      if (!accepts(row)) throw mismatch();
      return CompilerDirectives.castExact(row, type);
    }

    private GeneratedMessage trusted(Object row) {
      assertAccepted(row);
      return CompilerDirectives.castExact(row, type);
    }

    @Override
    public Object read(Object row) {
      return message(row).get(ordinal());
    }

    @Override
    public long readLong(Object row) throws UnexpectedResultException {
      return longOf(message(row));
    }

    @Override
    protected long readLongBound(Object row) throws UnexpectedResultException {
      return longOf(trusted(row));
    }

    private long longOf(GeneratedMessage message) throws UnexpectedResultException {
      if (int64) return message.getLong(ordinal());
      Object value = message.get(ordinal());
      if (value instanceof Long number) return number;
      throw new UnexpectedResultException(value);
    }

    @Override
    public double readDouble(Object row) throws UnexpectedResultException {
      return doubleOf(message(row));
    }

    @Override
    protected double readDoubleBound(Object row) throws UnexpectedResultException {
      return doubleOf(trusted(row));
    }

    private double doubleOf(GeneratedMessage message) throws UnexpectedResultException {
      if (float64) return message.getDouble(ordinal());
      throw new UnexpectedResultException(message.get(ordinal()));
    }

    @Override
    public boolean readBoolean(Object row) throws UnexpectedResultException {
      return booleanOf(message(row));
    }

    @Override
    protected boolean readBooleanBound(Object row) throws UnexpectedResultException {
      return booleanOf(trusted(row));
    }

    private boolean booleanOf(GeneratedMessage message) throws UnexpectedResultException {
      if (flag) return message.getBoolean(ordinal());
      throw new UnexpectedResultException(message.get(ordinal()));
    }

    @Override
    protected int lengthBound(Object row) {
      return lengthOf(trusted(row).get(ordinal()));
    }
  }

  @ExportLibrary(value = DataLibrary.class, receiverType = ProtoRow.class)
  public static final class ProtoRowDataExports {
    @ExportMessage
    static Schema getSchema(ProtoRow row) {
      return row.schema();
    }

    @Idempotent
    static boolean compact(ProtoRow row) {
      return row.compactScalars();
    }

    @ExportMessage
    static class Read {
      @Specialization(guards = "compact(row)")
      static Object scalar(ProtoRow row, int index) {
        return row.boxedScalar(index);
      }

      @Specialization(guards = "!compact(row)")
      static Object stored(ProtoRow row, int index, @CachedLibrary("row.storage") DataLibrary data) {
        return data.read(row.storage, index);
      }
    }

    @ExportMessage
    static class ReadLong {
      @Specialization(guards = "compact(row)")
      static long scalar(ProtoRow row, int index) {
        return row.scalar(index);
      }

      @Specialization(guards = "!compact(row)")
      static long stored(ProtoRow row, int index, @CachedLibrary("row.storage") DataLibrary data)
          throws UnexpectedResultException {
        return data.readLong(row.storage, index);
      }
    }

    @ExportMessage
    static double readDouble(
        ProtoRow row, int index, @CachedLibrary("row.storage") DataLibrary data)
        throws UnexpectedResultException {
      if (row.compactScalars()) throw new UnexpectedResultException(row.scalar(index));
      return data.readDouble(row.storage, index);
    }

    @ExportMessage
    static boolean readBoolean(
        ProtoRow row, int index, @CachedLibrary("row.storage") DataLibrary data)
        throws UnexpectedResultException {
      if (row.compactScalars()) throw new UnexpectedResultException(row.scalar(index));
      return data.readBoolean(row.storage, index);
    }
  }

  @ExportLibrary(value = DataLibrary.class, receiverType = SlabRow.class)
  public static final class SlabRowDataExports {
    @ExportMessage
    static Schema getSchema(SlabRow row) {
      return row.schema();
    }

    @TruffleBoundary
    static Object readSlow(SlabRow row, int index) {
      return row.get(index);
    }

    static ProtoPlan.FieldPlan fieldPlan(Layout layout, int type, int index) {
      return layout.plan(type).field(index);
    }

    static int fieldSlot(Layout layout, int type, int index) {
      return layout.slot(type, index);
    }

    @Idempotent
    static boolean validOrdinal(Layout layout, int type, int index) {
      return index >= 0 && index < layout.plan(type).size();
    }

    @ExportMessage
    static class Read {
      @Specialization(
          guards = {
            "row.layout == cachedLayout",
            "row.type == cachedType",
            "index == cachedIndex",
            "validOrdinal(cachedLayout, cachedType, cachedIndex)"
          },
          limit = "3")
      static Object cached(
          SlabRow row,
          int index,
          @Cached("row.layout") Layout cachedLayout,
          @Cached("row.type") int cachedType,
          @Cached("index") int cachedIndex,
          @Cached("fieldPlan(cachedLayout, cachedType, cachedIndex)") ProtoPlan.FieldPlan field,
          @Cached("fieldSlot(cachedLayout, cachedType, cachedIndex)") int offset) {
        if (row.owner.omitted(cachedType, cachedIndex, row.expanded)) return readSlow(row, cachedIndex);
        boolean has = present(row.owner.bytes, row.record, cachedIndex);
        if (field.repeated()) {
          if (!has) return SlabArray.EMPTY;
          int list = getInt(row.owner.bytes, row.record + offset);
          boolean expandChild = row.expanded || row.owner.expandChild(cachedType, cachedIndex);
          Object found = row.owner.cachedView(SlabMessage.listViewKey(list, expandChild));
          return found != null ? found : readSlow(row, cachedIndex);
        }
        if (!has) {
          return field.kind().message() ? Missing.INSTANCE : field.defaultValue();
        }
        int at = row.record + offset;
        byte[] slab = row.owner.bytes;
        return switch (field.kind()) {
          case INT32, SINT32, SFIXED32, ENUM -> (long) getInt(slab, at);
          case UINT32, FIXED32 -> Integer.toUnsignedLong(getInt(slab, at));
          case INT64, SINT64, SFIXED64 -> SlabFormat.getLong(slab, at);
          case FLOAT -> (double) Float.intBitsToFloat(getInt(slab, at));
          case DOUBLE -> Double.longBitsToDouble(SlabFormat.getLong(slab, at));
          case BOOL -> getInt(slab, at) != 0;
          case MESSAGE, GROUP -> {
            int child = getInt(slab, at);
            if (child >= 0) {
              Object found = row.owner.cachedHandle(handle(slab, child));
              if (found != null) yield found;
            }
            yield readSlow(row, cachedIndex);
          }
          case STRING, BYTES -> {
            int header = getInt(slab, at);
            Object found = row.owner.cachedHandle(stringHandle(slab, header));
            yield found != null ? found : readSlow(row, cachedIndex);
          }
          default -> {
            Object found = row.owner.cachedView(-(long) at);
            yield found != null ? found : readSlow(row, cachedIndex);
          }
        };
      }

      @Specialization(replaces = "cached")
      static Object generic(SlabRow row, int index) {
        return readSlow(row, index);
      }
    }

    @ExportMessage
    static long readLong(SlabRow row, int index) throws UnexpectedResultException {
      try {
        return row.getLong(index);
      } catch (ContractViolation invalid) {
        throw new UnexpectedResultException(readSlow(row, index));
      }
    }

    @ExportMessage
    static double readDouble(SlabRow row, int index) throws UnexpectedResultException {
      try {
        return row.getDouble(index);
      } catch (ContractViolation invalid) {
        throw new UnexpectedResultException(readSlow(row, index));
      }
    }

    @ExportMessage
    static boolean readBoolean(SlabRow row, int index) throws UnexpectedResultException {
      try {
        return row.getBoolean(index);
      } catch (ContractViolation invalid) {
        throw new UnexpectedResultException(readSlow(row, index));
      }
    }
  }

  @ExportLibrary(value = DataLibrary.class, receiverType = GeneratedMessage.class)
  public static final class GeneratedMessageDataExports {
    @ExportMessage
    static Schema getSchema(GeneratedMessage row) {
      return row.schema();
    }

    @ExportMessage
    static Object read(GeneratedMessage row, int index) {
      return row.get(index);
    }

    @ExportMessage
    static long readLong(GeneratedMessage row, int index) throws UnexpectedResultException {
      if (index < 0 || index >= row.schema().size())
        throw new ContractViolation("Invalid generated field/type");
      if (row.schema().field(index).kind() == Field.Kind.INT64) return row.getLong(index);
      Object value = row.get(index);
      if (value instanceof Long number) return number;
      throw new UnexpectedResultException(value);
    }

    @ExportMessage
    static double readDouble(GeneratedMessage row, int index) throws UnexpectedResultException {
      if (index < 0 || index >= row.schema().size())
        throw new ContractViolation("Invalid generated field/type");
      if (row.schema().field(index).kind() == Field.Kind.FLOAT64) return row.getDouble(index);
      throw new UnexpectedResultException(row.get(index));
    }

    @ExportMessage
    static boolean readBoolean(GeneratedMessage row, int index) throws UnexpectedResultException {
      if (index < 0 || index >= row.schema().size())
        throw new ContractViolation("Invalid generated field/type");
      if (row.schema().field(index).kind() == Field.Kind.BOOLEAN) return row.getBoolean(index);
      throw new UnexpectedResultException(row.get(index));
    }
  }
}
