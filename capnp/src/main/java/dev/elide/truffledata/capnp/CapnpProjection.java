package dev.elide.truffledata.capnp;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import dev.elide.truffledata.AbstractRow;
import dev.elide.truffledata.DataLibrary;
import dev.elide.truffledata.Schema;
import dev.elide.truffledata.TruffleRow;
import dev.elide.truffledata.Values;
import java.nio.ByteBuffer;
import java.util.Objects;

/** A schema-specific projection of a capnpc-java reader as a borrowed TruffleData row. */
public final class CapnpProjection<R> {
  @FunctionalInterface
  public interface Getter<R> {
    Object read(R reader, int ordinal);
  }

  private final CapnpPlan<R> plan;
  private final Schema schema;
  private final Getter<R> getter;

  public CapnpProjection(CapnpPlan<R> plan, Schema schema, Getter<R> getter) {
    this.plan = Objects.requireNonNull(plan);
    this.schema = Objects.requireNonNull(schema);
    this.getter = Objects.requireNonNull(getter);
  }

  public AbstractRow borrow(ByteBuffer frame) {
    return new Row<>(this, plan.borrow(frame));
  }

  @ExportLibrary(DataLibrary.class)
  static final class Row<R> extends TruffleRow {
    private final Getter<R> getter;
    private final R reader;

    Row(CapnpProjection<R> plan, R reader) {
      super(plan.schema);
      this.getter = plan.getter;
      this.reader = reader;
    }

    @Override
    protected boolean scoped() {
      return true;
    }

    @ExportMessage
    Schema getSchema() {
      return descriptor;
    }

    @ExportMessage
    @TruffleBoundary
    Object read(int index) {
      var field = descriptor.field(index);
      return Values.validate(field, getter.read(reader, index));
    }
  }
}
