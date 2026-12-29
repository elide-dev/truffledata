package dev.elide.truffledata;

import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.*;
import com.oracle.truffle.api.nodes.*;
import com.oracle.truffle.api.object.*;
import dev.elide.truffledata.truffle.TruffleData;
import java.math.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class CoreTest {
  @Test
  void wideSchemaLookupPreservesAmbiguityAndHashCollisions() {
    var fields = new ArrayList<Field>();
    for (int i = 0; i < 2048; i++) fields.add(Field.requiredLong("column" + i));
    fields.add(Field.requiredLong("Aa"));
    fields.add(Field.requiredLong("BB")); // same String hash, different name
    fields.add(Field.requiredLong("duplicate"));
    fields.add(Field.requiredLong("duplicate"));
    fields.add(Field.requiredLong("duplicate"));
    var schema = new Schema(fields);
    for (int i = 0; i < 2048; i++) assertEquals(i, schema.indexOf("column" + i));
    assertEquals(2048, schema.indexOf("Aa"));
    assertEquals(2049, schema.indexOf("BB"));
    assertEquals(-1, schema.indexOf("duplicate"));
    assertEquals(-1, schema.indexOf("absent"));
    assertEquals(-1, Schema.of().indexOf("column0"));
    assertEquals("duplicate", schema.field(2050).name());
  }

  @Test
  void immutableStoragePayloadWalkPreservesExactBudgetsAndFacadeContracts() {
    try (var context = org.graalvm.polyglot.Context.newBuilder("td-test").build()) {
      context.initialize("td-test");
      context.enter();
      try {
        var language = TestLanguage.current().language();
        var childSchema =
            Schema.of(Field.requiredLong("n"), new Field("s", Field.Kind.STRING, false, false));
        var childLayout = new StaticLayout(language, childSchema, Limits.DEFAULT);
        var schema =
            Schema.of(
                Field.integer("n", 8, true, true, true),
                new Field("d", Field.Kind.FLOAT64, true, true),
                new Field("b", Field.Kind.BOOLEAN, true, true),
                new Field("text", Field.Kind.STRING, true, true),
                new Field("bytes", Field.Kind.ARRAY, false, false),
                new Field("values", Field.Kind.ARRAY, false, false),
                new Field("child", Field.Kind.ANY, false, false),
                new Field("exact", Field.Kind.EXACT, false, false));
        var layout = new StaticLayout(language, schema, Limits.DEFAULT);
        for (AbstractRow child :
            List.of(childLayout.create(1000L, "x"), row(childSchema, 1000L, "x"))) {
          for (Object absent : List.of(7L, DataNull.INSTANCE, Missing.INSTANCE)) {
            Object[] values = {
              absent,
              absent instanceof Long ? 1.5 : absent,
              absent instanceof Long ? true : absent,
              "abc",
              DataArray.copyOfBytes(new byte[] {1, 2, 3}),
              new DataArray(new Object[] {child, "yz", 17L}),
              child,
              new ExactNumber(new BigDecimal("0.1"))
            };
            for (SnapshotStorage storage : List.of(layout.create(values), row(schema, values))) {
              assertPayloadLimits((AbstractRow) storage, 18, 14);
              var facade = new SnapshotFacade(schema, storage, values);
              assertEquals(absent != Missing.INSTANCE, facade.hasValue(0));
              assertPayloadLimits(facade, 18, 14);
            }
          }
        }
        var stored = childLayout.create(1000L, "x");
        var dishonest = new SnapshotFacade(childSchema, stored, new Object[] {1000L, "more"});
        assertThrows(
            AssertionError.class, () -> new PayloadBudget(Limits.DEFAULT).accept(dishonest));
        var otherSchema = Schema.of(childSchema.field(0), childSchema.field(1));
        var wrongSchema = new SnapshotFacade(otherSchema, stored, new Object[] {1000L, "x"});
        assertThrows(
            ContractViolation.class, () -> new PayloadBudget(Limits.DEFAULT).accept(wrongSchema));
        var plainRow =
            new AbstractRow(childSchema) {
              @Override
              public Object readValue(int index) {
                return index == 0 ? 1L : Missing.INSTANCE;
              }
            };
        assertTrue(plainRow.hasValue(0));
        assertFalse(plainRow.hasValue(1));
      } finally {
        context.leave();
      }
    }
  }

  private static void assertPayloadLimits(AbstractRow row, long cells, long bytes) {
    new PayloadBudget(new Limits(1, row.schema().size(), cells, bytes)).accept(row);
    assertThrows(
        ContractViolation.class,
        () -> new PayloadBudget(new Limits(1, row.schema().size(), cells - 1, bytes)).accept(row));
    assertThrows(
        ContractViolation.class,
        () -> new PayloadBudget(new Limits(1, row.schema().size(), cells, bytes - 1)).accept(row));
    var parent = new PayloadBudget(new Limits(1, row.schema().size(), cells * 2, bytes * 2));
    new PayloadBudget(Limits.DEFAULT, parent).accept(row);
    new PayloadBudget(Limits.DEFAULT, parent).accept(row);
    assertThrows(
        ContractViolation.class, () -> new PayloadBudget(Limits.DEFAULT, parent).accept(row));
  }

  @Test
  void immutableStoragePreservesDepthLimitsIncludingPrimitiveAndEmptyRows() {
    try (var context = org.graalvm.polyglot.Context.newBuilder("td-test").build()) {
      context.initialize("td-test");
      context.enter();
      try {
        for (var schema :
            List.of(
                Schema.of(),
                Schema.of(Field.requiredLong("n")),
                Schema.of(new Field("s", Field.Kind.STRING, false, false)))) {
          Object[] values =
              schema.size() == 0
                  ? new Object[0]
                  : new Object[] {schema.field(0).kind() == Field.Kind.INT64 ? 1000L : "x"};
          var layout = new StaticLayout(TestLanguage.current().language(), schema, Limits.DEFAULT);
          for (SnapshotStorage storage : List.of(layout.create(values), row(schema, values))) {
            for (AbstractRow tested :
                List.of((AbstractRow) storage, new SnapshotFacade(schema, storage, values))) {
              Object nested = tested;
              for (int i = 0; i < 127; i++) nested = new DataArray(new Object[] {nested});
              new PayloadBudget(Limits.DEFAULT).accept(nested);
              Object atLimit = new DataArray(new Object[] {nested});
              if (schema.size() == 0) new PayloadBudget(Limits.DEFAULT).accept(atLimit);
              else
                assertThrows(
                    ContractViolation.class,
                    () -> new PayloadBudget(Limits.DEFAULT).accept(atLimit));
              Object tooDeep = new DataArray(new Object[] {atLimit});
              assertThrows(
                  ContractViolation.class, () -> new PayloadBudget(Limits.DEFAULT).accept(tooDeep));
            }
          }
        }
      } finally {
        context.leave();
      }
    }
  }

  @com.oracle.truffle.api.library.ExportLibrary(DataLibrary.class)
  static final class SnapshotFacade extends TruffleRow {
    private final SnapshotStorage storage;
    private final Object[] values;

    SnapshotFacade(Schema schema, SnapshotStorage storage, Object[] values) {
      super(schema);
      this.storage = storage;
      this.values = values;
    }

    @Override
    protected SnapshotStorage payloadStorage() {
      return storage;
    }

    @com.oracle.truffle.api.library.ExportMessage
    Schema getSchema() {
      return descriptor;
    }

    @com.oracle.truffle.api.library.ExportMessage
    Object read(int index) {
      return values[index];
    }
  }

  @Test
  void directPrimitiveStaticAccessPreservesStatesAndParentBudgets() {
    try (var context = org.graalvm.polyglot.Context.newBuilder("td-test").build()) {
      context.initialize("td-test");
      context.enter();
      try {
        var schema =
            Schema.of(
                Field.integer("n", 32, true, true, true),
                new Field("d", Field.Kind.FLOAT64, true, true),
                new Field("b", Field.Kind.BOOLEAN, true, true));
        var layout = new StaticLayout(TestLanguage.current().language(), schema, Limits.DEFAULT);
        var row = layout.create(1000L, 1.5, true);
        assertEquals(1000, layout.getLong(row, 0));
        assertEquals(1.5, layout.getDouble(row, 1));
        assertTrue(layout.getBoolean(row, 2));
        assertThrows(ContractViolation.class, () -> layout.getDouble(row, 0));
        assertThrows(ContractViolation.class, () -> layout.getBoolean(row, 0));
        assertThrows(IndexOutOfBoundsException.class, () -> layout.getLong(row, -1));
        var other = new StaticLayout(TestLanguage.current().language(), schema, Limits.DEFAULT);
        assertThrows(ContractViolation.class, () -> other.getLong(row, 0));
        assertThrows(ContractViolation.class, () -> other.get(row, 0));
        assertThrows(ContractViolation.class, () -> other.getDouble(row, 1));
        assertThrows(ContractViolation.class, () -> other.getBoolean(row, 2));
        assertThrows(ContractViolation.class, () -> layout.getLong(row, 1));
        for (Object absent : List.of(DataNull.INSTANCE, Missing.INSTANCE)) {
          var empty = layout.create(absent, absent, absent);
          assertSame(absent, layout.get(empty, 0));
          assertThrows(ContractViolation.class, () -> layout.getLong(empty, 0));
          assertThrows(ContractViolation.class, () -> layout.getDouble(empty, 1));
          assertThrows(ContractViolation.class, () -> layout.getBoolean(empty, 2));
        }
        var parent = new PayloadBudget(new Limits(10, 10, 3, 0));
        Object[] values = {1000L, 1.5, true};
        layout.read(i -> values[i], parent);
        assertThrows(ContractViolation.class, () -> layout.read(i -> values[i], parent));
        assertThrows(ContractViolation.class, () -> layout.create(2147483648L, 1.5, true));
        assertThrows(ContractViolation.class, () -> layout.create("bad", 1.5, true));
      } finally {
        context.leave();
      }
    }
  }

  @Test
  void listSnapshotsOwnAndValidateTheirElements() {
    var source = new java.util.ArrayList<Object>(java.util.List.of(7L, "value"));
    var snapshot = DataArray.copyOf(source);
    source.set(0, 9L);
    source.clear();
    assertEquals(2, snapshot.size());
    assertEquals(7L, snapshot.get(0));
    assertEquals("value", snapshot.get(1));
    assertEquals(0, DataArray.copyOf(java.util.List.of()).size());
    assertThrows(ContractViolation.class, () -> DataArray.copyOf(java.util.List.of(new Object())));
  }

  @Test
  void cachedNullableStaticIntegersKeepAbsenceDistinct() {
    try (var context = org.graalvm.polyglot.Context.newBuilder("td-test").build()) {
      context.initialize("td-test");
      context.enter();
      try {
        var schema = Schema.of(Field.integer("n", 32, true, true, true));
        var layout = new StaticLayout(TestLanguage.current().language(), schema, Limits.DEFAULT);
        var target = new ReadRoot().getCallTarget();
        assertEquals(1000L, target.call(layout.create(1000L)));
        assertThrows(ContractViolation.class, () -> target.call(layout.create(DataNull.INSTANCE)));
        assertThrows(ContractViolation.class, () -> target.call(layout.create(Missing.INSTANCE)));
        assertEquals(-1000L, target.call(layout.create(-1000L)));
      } finally {
        context.leave();
      }
    }
  }

  @Test
  void cumulativeBudgetSharesThePayloadWalkAndDoesNotReset() {
    var nested = new UncheckedRow(new Field("s", Field.Kind.STRING, false, false), "abc");
    var schema = Schema.of(new Field("row", Field.Kind.RECORD, false, false));
    var parent = new PayloadBudget(new Limits(10, 10, 10, 6));
    var source =
        new Batch.Source<RuntimeException>() {
          public boolean next() {
            return true;
          }

          public Object read(int column) {
            return nested;
          }
        };
    assertEquals(1, Batch.read(schema, 1, Limits.DEFAULT, source, parent).size());
    assertEquals(1, nested.reads, "Parent accounting must not traverse the row again");
    assertThrows(
        ContractViolation.class, () -> Batch.read(schema, 1, Limits.DEFAULT, source, parent));
    assertEquals(2, nested.reads);
    var cells = new PayloadBudget(new Limits(1, 1, Long.MAX_VALUE, 0));
    cells.cells(Long.MAX_VALUE);
    assertThrows(ContractViolation.class, () -> cells.cells(1));
  }

  @Test
  void directBatchFillingPreservesRetentionNullityAndSourcePosition() throws Exception {
    Schema schema =
        Schema.of(Field.requiredLong("n"), new Field("s", Field.Kind.STRING, true, false));
    var source =
        new Batch.Source<Exception>() {
          int row = -1;
          int reads;

          public boolean next() {
            return ++row < 3;
          }

          public Object read(int column) {
            reads++;
            return column == 0 ? (Object) (long) row : row == 1 ? DataNull.INSTANCE : "ok";
          }
        };
    Batch first = Batch.read(schema, 2, Limits.DEFAULT, source);
    assertEquals(1, source.row, "Full batches must not consume a lookahead row");
    Batch last = Batch.read(schema, 2, Limits.DEFAULT, source);
    assertEquals(2, first.size());
    assertEquals(1, last.size());
    assertEquals(6, source.reads);
    var data = DataLibrary.factory().getUncached();
    assertEquals(0L, data.readLong(first.row(0), 0));
    assertSame(DataNull.INSTANCE, data.read(first.row(1), 1));
    assertEquals(2L, data.readLong(last.row(0), 0));
    assertThrows(IndexOutOfBoundsException.class, () -> last.row(1));
  }

  @Test
  void directBatchFillingEnforcesStructuralPayloadAndValueContracts() {
    var source =
        new Batch.Source<RuntimeException>() {
          int advances;

          public boolean next() {
            advances++;
            return true;
          }

          public Object read(int column) {
            return "abc";
          }
        };
    Schema strings = Schema.of(new Field("s", Field.Kind.STRING, false, false));
    assertThrows(
        ContractViolation.class, () -> Batch.read(strings, 2, new Limits(1, 1, 1, 10), source));
    assertEquals(0, source.advances);
    assertThrows(
        ContractViolation.class, () -> Batch.read(strings, 1, new Limits(1, 1, 1, 5), source));
    assertThrows(
        ContractViolation.class,
        () -> Batch.read(Schema.of(Field.requiredLong("n")), 1, Limits.DEFAULT, source));
    var failure = new java.sql.SQLException("source failed");
    var broken =
        new Batch.Source<java.sql.SQLException>() {
          public boolean next() throws java.sql.SQLException {
            throw failure;
          }

          public Object read(int column) {
            throw new AssertionError("unreachable");
          }
        };
    assertSame(
        failure,
        assertThrows(
            java.sql.SQLException.class, () -> Batch.read(strings, 1, Limits.DEFAULT, broken)));
  }

  @com.oracle.truffle.api.library.ExportLibrary(DataLibrary.class)
  static final class UncheckedRow extends TruffleRow {
    final Object value;
    int reads;

    UncheckedRow(Field field, Object value) {
      super(Schema.of(field));
      this.value = value;
    }

    @com.oracle.truffle.api.library.ExportMessage
    Schema getSchema() {
      return descriptor;
    }

    @com.oracle.truffle.api.library.ExportMessage
    Object read(int index) {
      reads++;
      return value;
    }

    @com.oracle.truffle.api.library.ExportMessage
    boolean isPresent(int index) {
      return value != Missing.INSTANCE;
    }
  }

  @Test
  void strictAssertionsCatchBrokenExportsWithoutRereadingValues() throws Exception {
    assertTrue(
        Boolean.getBoolean("truffledata.strict"), "Correctness suite must enable strict mode");
    var data = DataLibrary.factory().getUncached();
    for (Object invalid : List.of(DataNull.INSTANCE, Missing.INSTANCE, "wrong type", 128L)) {
      var broken = new UncheckedRow(Field.integer("a", 8, true, false, false), invalid);
      assertThrows(AssertionError.class, () -> data.read(broken, 0));
      assertEquals(1, broken.reads);
      assertThrows(AssertionError.class, () -> data.readLong(broken, 0));
      assertEquals(2, broken.reads);
    }
    var valid = new UncheckedRow(Field.requiredLong("a"), 1000L);
    assertEquals(1000L, data.readLong(valid, 0));
    assertEquals(1, valid.reads);
    var length =
        new Field("a", Field.Kind.STRING, false, false)
            .withConstraints(
                Constraints.NONE.withLength(
                    new Constraints.Length(3, 3, Constraints.LengthUnit.UTF16)));
    var brokenLength = new UncheckedRow(length, "x");
    assertThrows(
        AssertionError.class, () -> ReadLengthNodeGen.getUncached().execute(brokenLength, 0));
    assertEquals(1, brokenLength.reads);
    var nullable =
        new UncheckedRow(new Field("a", Field.Kind.INT64, true, true), DataNull.INSTANCE);
    assertSame(DataNull.INSTANCE, data.read(nullable, 0));
    assertThrows(UnexpectedResultException.class, () -> data.readLong(nullable, 0));
  }

  @Test
  void compactBytesOwnTheirSnapshotAndPreserveUnsignedGuestValues() throws Exception {
    byte[] input = {0, 127, (byte) 128, (byte) 255};
    DataArray bytes = DataArray.copyOfBytes(input);
    input[3] = 0;
    assertTrue(bytes.isBytes());
    assertEquals(255L, bytes.get(3));
    assertEquals(128L, InteropLibrary.getUncached().readArrayElement(TruffleData.guest(bytes), 2));
    assertThrows(
        InvalidArrayIndexException.class,
        () -> InteropLibrary.getUncached().readArrayElement(TruffleData.guest(bytes), 4));
    var buffer = java.nio.ByteBuffer.wrap(input);
    buffer.position(1);
    buffer.limit(3);
    DataArray slice = DataArray.copyOfBytes(buffer);
    assertEquals(1, buffer.position());
    assertEquals(2, slice.size());
    input[1] = 0;
    assertEquals(127L, slice.get(0));
    new PayloadBudget(new Limits(1, 1, 4, 0)).accept(bytes);
    assertThrows(
        ContractViolation.class, () -> new PayloadBudget(new Limits(1, 1, 3, 0)).accept(bytes));
    var field =
        new Field("bytes", Field.Kind.ARRAY, false, false)
            .withConstraints(
                Constraints.NONE.withElement(Field.integer("byte", 8, true, false, false)));
    assertThrows(ContractViolation.class, () -> Values.validate(field, bytes));
    DataArray signed = DataArray.copyOfBytes(new byte[] {0, 127});
    assertSame(signed, Values.validate(field, signed));
    var narrow =
        field.withConstraints(
            Constraints.NONE.withElement(
                Field.requiredLong("byte")
                    .withConstraints(
                        Constraints.NONE.withIntegerRange(new Constraints.IntegerRange(1, 255)))));
    assertThrows(ContractViolation.class, () -> Values.validate(narrow, bytes));
    DataArray empty = DataArray.copyOfBytes(new byte[0]);
    assertSame(empty, Values.validate(narrow, empty));
  }

  @Test
  void compactBytesPreserveNestingBudgets() {
    Object compact = DataArray.copyOfBytes(new byte[] {1});
    Object boxed = new DataArray(new Object[] {1L});
    Field field =
        new Field("array", Field.Kind.ARRAY, false, false)
            .withConstraints(Constraints.NONE.withElement(Field.requiredLong("item")));
    for (int i = 0; i < 128; i++) {
      compact = new DataArray(new Object[] {compact});
      boxed = new DataArray(new Object[] {boxed});
      field =
          new Field("array", Field.Kind.ARRAY, false, false)
              .withConstraints(Constraints.NONE.withElement(field));
    }
    Field contract = field;
    for (Object value : new Object[] {compact, boxed}) {
      assertThrows(ContractViolation.class, () -> Values.validate(contract, value));
      assertThrows(ContractViolation.class, () -> new PayloadBudget(Limits.DEFAULT).accept(value));
    }
  }

  private static Batch.Row row(Schema schema, Object... values) {
    return Batch.copyOf(schema, Collections.singletonList(values), Limits.DEFAULT).row(0);
  }

  @Test
  void validatesAndRetainsSnapshot() throws Exception {
    Schema schema = Schema.of(Field.requiredLong("a"));
    Object[] input = {1000L};
    Batch.Row row = row(schema, input);
    input[0] = 9L;
    assertEquals(1000L, DataLibrary.factory().getUncached().readLong(row, 0));
    assertThrows(ContractViolation.class, () -> row(schema, DataNull.INSTANCE));
    assertThrows(ContractViolation.class, () -> row(schema, Missing.INSTANCE));
    assertThrows(ContractViolation.class, () -> row(schema, 1.5));
    assertThrows(ContractViolation.class, () -> row(schema, new BigInteger("9223372036854775808")));
  }

  @Test
  void absenceNullAndDuplicateLabels() throws Exception {
    Schema schema = Schema.of(new Field("a", Field.Kind.INT64, true, true));
    var nullRow = TruffleData.guest(row(schema, DataNull.INSTANCE));
    var missingRow = TruffleData.guest(row(schema, Missing.INSTANCE));
    InteropLibrary io = InteropLibrary.getUncached();
    assertTrue(io.isNull(io.readMember(nullRow, "a")));
    assertFalse(io.isMemberReadable(missingRow, "a"));
    assertThrows(UnknownIdentifierException.class, () -> io.readMember(missingRow, "a"));
    assertThrows(InvalidArrayIndexException.class, () -> io.readArrayElement(missingRow, 0));
    assertThrows(
        InvalidArrayIndexException.class, () -> io.readArrayElement(nullRow, Long.MAX_VALUE));
    var duplicate =
        TruffleData.guest(row(Schema.of(Field.requiredLong("a"), Field.requiredLong("a")), 1L, 2L));
    assertFalse(io.isMemberReadable(duplicate, "a"));
    assertEquals(2L, io.readArrayElement(duplicate, 1));
  }

  @Test
  void picFallsBackCorrectlyBeyondBudget() {
    ReadRoot root = new ReadRoot();
    for (int i = 0; i < 10; i++) {
      var row = row(Schema.of(Field.requiredLong("a")), (long) i);
      assertEquals((long) i, root.getCallTarget().call(row));
    }
    assertTrue(NodeUtil.countNodes(root) <= 128, "Read PIC node budget exceeded");
    var specializations = com.oracle.truffle.api.dsl.Introspection.getSpecializations(root.read);
    for (var specialization : specializations) assertTrue(specialization.getInstances() <= 3);
    assertTrue(
        specializations.stream()
            .anyMatch(info -> info.getMethodName().equals("generic") && info.isActive()));
    var nullable = row(Schema.of(new Field("a", Field.Kind.INT64, true, false)), DataNull.INSTANCE);
    assertThrows(ContractViolation.class, () -> root.getCallTarget().call(nullable));
  }

  @Test
  void dynamicShapesAndTypeMutationCannotLeakStaleFacts() {
    DynamicObject object = new DynamicObject(Shape.newBuilder().build()) {};
    DynamicObject.PutNode put = DynamicObject.PutNode.getUncached();
    put.execute(object, "a", 1000L);
    DynamicRecord row = new DynamicRecord(object, Schema.of(Field.requiredLong("a")));
    ReadRoot root = new ReadRoot();
    for (int i = 0; i < 10000; i++) assertEquals(1000L, root.getCallTarget().call(row));
    put.execute(object, "extra", true);
    put.execute(object, "a", 2000L);
    assertEquals(2000L, root.getCallTarget().call(row));
    put.execute(object, "a", DataNull.INSTANCE);
    assertThrows(ContractViolation.class, () -> root.getCallTarget().call(row));
    put.execute(object, "a", 3.5);
    assertThrows(ContractViolation.class, () -> root.getCallTarget().call(row));
    put.execute(object, "a", 3000L);
    assertEquals(3000L, root.getCallTarget().call(row));
    DynamicObject.RemoveKeyNode.getUncached().execute(object, "a");
    assertThrows(ContractViolation.class, () -> root.getCallTarget().call(row));
  }

  @Test
  void dynamicRecordRejectsDuplicateLabelSchemas() throws Exception {
    DynamicObject object = new DynamicObject(Shape.newBuilder().build()) {};
    // Same-kind duplicate labels alias a single DynamicObject slot and would surface another
    // ordinal's value/presence silently; the representation rejects the schema at construction.
    var sameKind = Schema.of(Field.requiredLong("a"), Field.requiredLong("a"));
    var e = assertThrows(IllegalArgumentException.class, () -> new DynamicRecord(object, sameKind));
    var message = e.getMessage();
    assertNotNull(message);
    assertTrue(message.contains("a"), message);
    // ANY duplicates satisfy their own contract, so aliasing is undetectable at validate-time.
    var anyKind =
        Schema.of(
            new Field("x", Field.Kind.ANY, true, true), new Field("x", Field.Kind.ANY, true, true));
    assertThrows(IllegalArgumentException.class, () -> new DynamicRecord(object, anyKind));
    // A triple-duplicate schema (mirrors wideSchemaLookupPreservesAmbiguityAndHashCollisions)
    // is rejected too; the message reports the colliding label.
    var triple =
        Schema.of(Field.requiredLong("a"), Field.requiredLong("a"), Field.requiredLong("a"));
    assertThrows(IllegalArgumentException.class, () -> new DynamicRecord(object, triple));
    // Distinct names still construct and read through the live view: no regression.
    DynamicObject.PutNode.getUncached().execute(object, "a", 1L);
    var row = new DynamicRecord(object, Schema.of(Field.requiredLong("a")));
    var data = DataLibrary.factory().getUncached();
    assertEquals(1L, data.readLong(row, 0));
  }

  @Test
  void structuralAndPayloadBudgetsFailClosed() {
    Schema schema = Schema.of(new Field("s", Field.Kind.STRING, false, false));
    assertThrows(
        ContractViolation.class,
        () ->
            Batch.copyOf(
                schema, Collections.singletonList(new Object[] {"abcd"}), new Limits(1, 1, 1, 2)));
    assertThrows(
        ContractViolation.class,
        () ->
            Batch.copyOf(
                schema, List.of(new Object[] {"a"}, new Object[] {"b"}), new Limits(1, 1, 1, 100)));
  }

  @Test
  void exactNumbersDoNotSilentlyRound() throws Exception {
    InteropLibrary io = InteropLibrary.getUncached();
    Object decimal = TruffleData.guest(Values.normalize(new BigDecimal("0.1")));
    assertFalse(io.fitsInDouble(decimal));
    assertThrows(UnsupportedMessageException.class, () -> io.asDouble(decimal));
    Object unsigned = TruffleData.guest(Values.normalize(new BigInteger("18446744073709551615")));
    assertFalse(io.fitsInLong(unsigned));
    assertEquals(new BigInteger("18446744073709551615"), io.asBigInteger(unsigned));
  }

  static final class ReadRoot extends RootNode {
    @Child private ReadLongNode read = ReadLongNode.create();

    ReadRoot() {
      super(null);
    }

    @Override
    public Object execute(VirtualFrame frame) {
      return read.execute(frame.getArguments()[0], 0);
    }
  }
}
