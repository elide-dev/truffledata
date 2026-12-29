package dev.elide.truffledata;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/** PE-safe contract validation helpers keeping slow paths behind {@link TruffleBoundary}. */
final class TruffleValues {
  private TruffleValues() {}

  static Object validate(Field field, Object value) {
    return validate(field, value, 0);
  }

  private static Object validate(Field field, Object value, int depth) {
    if (depth > 128) throw violation(field, "contract nesting budget");
    if (value == Missing.INSTANCE) {
      if (!field.optional()) throw violation(field, "missing");
    } else if (value == DataNull.INSTANCE) {
      if (!field.nullable()) throw violation(field, "null");
    } else {
      boolean valid =
          switch (field.kind()) {
            case INT64 -> value instanceof Long;
            case FLOAT64 -> value instanceof Double;
            case BOOLEAN -> value instanceof Boolean;
            case STRING -> value instanceof String;
            case EXACT -> value instanceof ExactNumber;
            case ARRAY -> value instanceof OwnedArray || value instanceof BorrowedArray;
            case RECORD -> value instanceof AbstractRow;
            case ANY -> true;
          };
      if (!valid) throw violation(field, "type mismatch");
      if (field.kind() == Field.Kind.ANY
          && !(value instanceof BorrowedArray)
          && !(value instanceof AbstractRow)) requireInterop(value);
      validateConstraints(field, value, depth);
    }
    return value;
  }

  static long validateLong(Field field, long value) {
    var width = field.constraints().integer();
    if (width != null && (value < width.minimum() || value > width.maximum()))
      throw violation(field, "integer width");
    var range = field.constraints().integerRange();
    if (range != null && (value < range.min() || value > range.max()))
      throw violation(field, "integer range");
    return value;
  }

  @TruffleBoundary
  private static void requireInterop(Object value) {
    Values.requireInterop(value);
  }

  private static void validateConstraints(Field field, Object value, int depth) {
    Constraints facts = field.constraints();
    if (facts == Constraints.NONE) return;
    if (value instanceof Long n) validateLong(field, n);
    if (facts.floatBits() == 32
        && value instanceof Double n
        && !Double.isNaN(n)
        && (double) n.floatValue() != n) throw violation(field, "floating width");
    var length = facts.length();
    if (length != null) {
      int size =
          value instanceof OwnedArray a
              ? a.size()
              : value instanceof BorrowedArray a
                  ? a.size()
                  : stringLength((String) value, length.unit());
      if (size < length.min() || size > length.max()) throw violation(field, "length");
    }
    var element = facts.element();
    if (element != null
        && value instanceof OwnedArray array
        && !(depth < 128 && array.isBytes() && acceptsUnsignedBytes(element)))
      validateElements(element, array, depth);
    if (element != null && value instanceof BorrowedArray array) {
      array.size();
      if (!(depth < 128 && array instanceof BorrowedBinary && acceptsUnsignedBytes(element)))
        validateBorrowedElements(element, array, depth);
    }
    var recordType = facts.recordType();
    if (recordType != null
        && value instanceof AbstractRow row
        && !recordType.equals(row.schema().typeName())) throw violation(field, "record type");
    if (value instanceof ExactNumber number && (facts.integer() != null || facts.decimal() != null))
      validateExact(field, number);
  }

  @TruffleBoundary
  private static void validateElements(Field element, OwnedArray array, int depth) {
    for (int i = 0; i < array.size(); i++) validate(element, array.get(i), depth + 1);
  }

  @TruffleBoundary
  private static void validateBorrowedElements(Field field, BorrowedArray array, int depth) {
    for (int i = 0; i < array.size(); i++) validate(field, array.element(i), depth + 1);
  }

  private static boolean acceptsUnsignedBytes(Field field) {
    if (field.kind() == Field.Kind.ANY) return true;
    if (field.kind() != Field.Kind.INT64) return false;
    var width = field.constraints().integer();
    var range = field.constraints().integerRange();
    return (width == null || (width.minimum() <= 0 && width.maximum() >= 255))
        && (range == null || (range.min() <= 0 && range.max() >= 255));
  }

  static int stringLength(String value, Constraints.LengthUnit unit) {
    return unit == Constraints.LengthUnit.CODE_POINTS ? codePointLength(value) : value.length();
  }

  @TruffleBoundary
  private static int codePointLength(String value) {
    return value.codePointCount(0, value.length());
  }

  @TruffleBoundary
  private static void validateExact(Field field, ExactNumber value) {
    Values.validate(field, value);
  }

  @TruffleBoundary
  private static ContractViolation violation(Field field, String reason) {
    return new ContractViolation("Field '" + field.name() + "': " + reason);
  }
}
