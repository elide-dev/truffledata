package dev.elide.truffledata.protobuf;

import static dev.elide.truffledata.protobuf.ProtoPlan.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.elide.truffledata.ContractViolation;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Schema-gate coverage for {@link ProtoJsonType#classify(ProtoPlan)}: hand-declared well-known-type
 * plans whose specialized fields sit in a oneof must be rejected before the specialized ProtoJSON
 * decoders reach the double {@code set} that oneof last-write-wins clearing would otherwise corrupt
 * silently.
 */
class WellKnownTypeSchemaTest {

  @Test
  void oneofShapedTimestampIsRejectedAtModelBuild() {
    var ex =
        assertThrows(
            ContractViolation.class,
            () ->
                LayoutTest.model(
                    LayoutTest.type(
                        "google.protobuf.Timestamp",
                        LayoutTest.member("seconds", 1, INT64, "", 0),
                        LayoutTest.member("nanos", 2, INT32, "", 0))));
    assertEquals("Invalid well-known-type schema", ex.getMessage());
  }

  @Test
  void oneofShapedDurationIsRejectedAtModelBuild() {
    var ex =
        assertThrows(
            ContractViolation.class,
            () ->
                LayoutTest.model(
                    LayoutTest.type(
                        "google.protobuf.Duration",
                        LayoutTest.member("seconds", 1, INT64, "", 0),
                        LayoutTest.member("nanos", 2, INT32, "", 0))));
    assertEquals("Invalid well-known-type schema", ex.getMessage());
  }

  @Test
  void oneofShapedAnyIsRejectedAtModelBuild() {
    var ex =
        assertThrows(
            ContractViolation.class,
            () ->
                LayoutTest.model(
                    LayoutTest.type(
                        "google.protobuf.Any",
                        LayoutTest.member("type_url", 1, STRING, "", 0),
                        LayoutTest.member("value", 2, BYTES, "", 0))));
    assertEquals("Invalid well-known-type schema", ex.getMessage());
  }

  @Test
  void canonicalTimestampDecodesBothFieldsWithoutLoss() {
    var plan =
        LayoutTest.model(
                LayoutTest.type(
                    "google.protobuf.Timestamp",
                    LayoutTest.scalar("seconds", 1, INT64, false),
                    LayoutTest.scalar("nanos", 2, INT32, false)))
            .type("google.protobuf.Timestamp");
    assertEquals(ProtoJsonType.TIMESTAMP, plan.jsonType());
    var row = plan.parseJson("\"2020-01-01T00:00:05.000000001Z\"");
    assertEquals(1577836805L, row.getLong(0));
    assertEquals(1L, row.getLong(1));
    assertTrue(row.has(0), "seconds presence lost");
    assertTrue(row.has(1), "nanos presence lost");
    var redecoded = plan.decode(plan.encode(row));
    assertEquals(1577836805L, redecoded.getLong(0));
    assertEquals(1L, redecoded.getLong(1));
  }

  @Test
  void valuePlanWithSharedOneofStillClassifies() {
    var nullEnum =
        new ProtoPlan.EnumType("google.protobuf.NullValue", true, Map.of("NULL_VALUE", 0));
    var plan =
        LayoutTest.model(
                LayoutTest.type(
                    "google.protobuf.Value",
                    new ProtoPlan.FieldPlan(
                        "null_value",
                        1,
                        ENUM,
                        false,
                        false,
                        true,
                        false,
                        false,
                        0,
                        "",
                        nullEnum,
                        0L),
                    new ProtoPlan.FieldPlan(
                        "number", 2, DOUBLE, false, false, true, false, false, 0, "", null, 0.0),
                    LayoutTest.member("string_value", 3, STRING, "", 0),
                    LayoutTest.member("bool_value", 4, BOOL, "", 0),
                    LayoutTest.member("struct_value", 5, MESSAGE, "google.protobuf.Struct", 0),
                    LayoutTest.member("list_value", 6, MESSAGE, "google.protobuf.ListValue", 0)),
                LayoutTest.type(
                    "google.protobuf.Struct",
                    LayoutTest.map("fields", 1, "google.protobuf.Struct.FieldsEntry")),
                LayoutTest.entry(
                    "google.protobuf.Struct.FieldsEntry",
                    LayoutTest.scalar("key", 1, STRING, false),
                    LayoutTest.message("value", 2, "google.protobuf.Value", false)),
                LayoutTest.type(
                    "google.protobuf.ListValue",
                    LayoutTest.message("values", 1, "google.protobuf.Value", true)))
            .type("google.protobuf.Value");
    assertEquals(ProtoJsonType.VALUE, plan.jsonType());
  }

  @Test
  void ordinaryMessageWithOneofFieldsStillClassifiesAsOrdinary() {
    var plan =
        LayoutTest.model(
                LayoutTest.type(
                    "Ordinary",
                    LayoutTest.member("a", 1, INT64, "", 0),
                    LayoutTest.member("b", 2, STRING, "", 0)))
            .type("Ordinary");
    assertEquals(ProtoJsonType.ORDINARY, plan.jsonType());
    var row = plan.parseJson("{\"a\":5}");
    assertEquals(5L, row.getLong(0));
    assertTrue(row.has(0));
    assertFalse(row.has(1));
  }
}
