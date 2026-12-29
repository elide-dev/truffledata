package dev.elide.truffledata;

import java.util.Objects;

/**
 * Presence and nullability are independent. Constraints describe values only when present/non-null.
 */
public record Field(
    String name, Kind kind, boolean nullable, boolean optional, Constraints constraints) {
  public enum Kind {
    INT64,
    FLOAT64,
    BOOLEAN,
    STRING,
    EXACT,
    ARRAY,
    RECORD,
    ANY
  }

  public Field(String name, Kind kind, boolean nullable, boolean optional) {
    this(name, kind, nullable, optional, Constraints.NONE);
  }

  public Field {
    Objects.requireNonNull(name);
    Objects.requireNonNull(kind);
    Objects.requireNonNull(constraints);
    var integer = constraints.integer();
    if (integer != null
        && kind
            != (integer.bits() == 128 || (integer.bits() == 64 && !integer.signed())
                ? Kind.EXACT
                : Kind.INT64))
      throw new IllegalArgumentException("Integer width incompatible with kind");
    var range = constraints.integerRange();
    if (range != null) {
      if (kind != Kind.INT64) throw new IllegalArgumentException("Integer range requires INT64");
      if (integer != null && (range.min() > integer.maximum() || range.max() < integer.minimum()))
        throw new IllegalArgumentException("Integer range and width have no intersection");
    }
    if (constraints.floatBits() != 0 && kind != Kind.FLOAT64)
      throw new IllegalArgumentException("Floating width requires FLOAT64");
    if (constraints.length() != null && kind != Kind.STRING && kind != Kind.ARRAY)
      throw new IllegalArgumentException("Length requires STRING or ARRAY");
    var length = constraints.length();
    if (length != null
        && (kind == Kind.ARRAY) != (length.unit() == Constraints.LengthUnit.ELEMENTS))
      throw new IllegalArgumentException("Length unit incompatible with kind");
    if (constraints.element() != null && kind != Kind.ARRAY)
      throw new IllegalArgumentException("Element contract requires ARRAY");
    if (constraints.recordType() != null && kind != Kind.RECORD)
      throw new IllegalArgumentException("Record identity requires RECORD");
    if (constraints.decimal() != null && kind != Kind.EXACT)
      throw new IllegalArgumentException("Decimal contract requires EXACT");
  }

  public static Field requiredLong(String name) {
    return new Field(name, Kind.INT64, false, false);
  }

  public static Field integer(
      String name, int bits, boolean signed, boolean nullable, boolean optional) {
    return new Field(
        name,
        bits == 128 || (bits == 64 && !signed) ? Kind.EXACT : Kind.INT64,
        nullable,
        optional,
        Constraints.NONE.withInteger(new Constraints.IntegerWidth(bits, signed)));
  }

  /** Signed 8-bit integer field ({@code Byte} / wire kind {@code Y}). */
  public static Field int8(String name, boolean nullable, boolean optional) {
    return integer(name, 8, true, nullable, optional);
  }

  /** Signed 16-bit integer field ({@code Short} / wire kind {@code H}). */
  public static Field int16(String name, boolean nullable, boolean optional) {
    return integer(name, 16, true, nullable, optional);
  }

  /** Signed 32-bit integer field ({@code Int} / wire kind {@code I}). */
  public static Field int32(String name, boolean nullable, boolean optional) {
    return integer(name, 32, true, nullable, optional);
  }

  /** Signed 64-bit integer field ({@code Long} / wire kind {@code L}). */
  public static Field int64(String name, boolean nullable, boolean optional) {
    return integer(name, 64, true, nullable, optional);
  }

  /** Unsigned 16-bit integer field ({@code Char} code unit / wire kind {@code C} numeric). */
  public static Field uint16(String name, boolean nullable, boolean optional) {
    return integer(name, 16, false, nullable, optional);
  }

  /** Single UTF-16 code-unit string field ({@code Char} JSON string / wire kind {@code C}). */
  public static Field charString(String name, boolean nullable, boolean optional) {
    return new Field(
        name,
        Kind.STRING,
        nullable,
        optional,
        Constraints.NONE.withLength(
            new Constraints.Length(1, 1, Constraints.LengthUnit.UTF16)));
  }

  /** IEEE 754 binary32 floating-point field ({@code Float} / wire kind {@code F}). */
  public static Field float32(String name, boolean nullable, boolean optional) {
    return new Field(
        name, Kind.FLOAT64, nullable, optional, Constraints.NONE.withFloatBits(32));
  }

  /** IEEE 754 binary64 floating-point field ({@code Double} / wire kind {@code D}). */
  public static Field float64(String name, boolean nullable, boolean optional) {
    return new Field(
        name, Kind.FLOAT64, nullable, optional, Constraints.NONE.withFloatBits(64));
  }

  /** UTF-8/UTF-16 text field ({@code String} / wire kind {@code S}). */
  public static Field string(String name, boolean nullable, boolean optional) {
    return new Field(name, Kind.STRING, nullable, optional);
  }

  /** Boolean field ({@code Boolean} / wire kind {@code B}). */
  public static Field bool(String name, boolean nullable, boolean optional) {
    return new Field(name, Kind.BOOLEAN, nullable, optional);
  }

  public Field withConstraints(Constraints value) {
    return new Field(name, kind, nullable, optional, value);
  }
}
