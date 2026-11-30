package dev.elide.truffledata.bench.plans;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.nodes.UnexpectedResultException;
import dev.elide.truffledata.DataLibrary;
import dev.elide.truffledata.capnp.CapnpProjection;
import dev.elide.truffledata.rkyv.RkyvVector;
import dev.elide.truffledata.rkyv.SvmRkyv;
import dev.elide.truffledata.yaml.YamlSession;
import example.staticplans.SampleSchema;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** One runtime binding per worker, with independent scoped documents. */
@org.jspecify.annotations.NullMarked
public final class PlanWorkload implements AutoCloseable {
  public static final List<String> FORMATS =
      List.of("json", "protobuf", "rkyv", "bebop", "yaml", "csv", "capnp");
  public static final int ROWS = 256;
  public static final long SUM = 32640;
  private final Scope binding = new Scope();
  private final Scope[] owners = {new Scope(), new Scope()};
  private final Object[][] retained = new Object[2][1];
  private final @org.jspecify.annotations.Nullable Object[] argument = new Object[1];
  private final Scope scratch = new Scope();
  private final byte[][] inputs = new byte[ROWS][];
  private final Decode decode;
  private final Read read;

  @FunctionalInterface
  private interface Decode {
    Object open(byte[] input, Scope scope);
  }

  private static final class Scope implements AutoCloseable {
    private @org.jspecify.annotations.Nullable AutoCloseable resource;

    <T extends AutoCloseable> T own(T value) {
      resource = value;
      return value;
    }

    public void close() throws Exception {
      if (resource != null) {
        var value = resource;
        resource = null;
        value.close();
      }
    }
  }

  public PlanWorkload(String format, TruffleLanguage<?> language) throws Exception {
    read = new Read(language, format.equals("rkyv"));
    try {
      decode =
          switch (format) {
            case "json" -> {
              var plan = binding.own(JsonRecord.PLAN.bind());
              yield (input, scope) -> scope.own(plan.decode(input));
            }
            case "yaml" -> {
              try (var session = YamlSession.open()) {
                var plan = binding.own(YamlRecord.PLAN.bind(session));
                yield (input, scope) -> scope.own(plan.decode(input));
              }
            }
            case "csv" -> (input, scope) -> scope.own(CsvRecord.PLAN.parse(input)).row(0);
            case "protobuf" -> (input, scope) -> ProtobufRecord.PLAN.decode(input);
            case "bebop" -> (input, scope) -> BebopRecord.PLAN.open(input).row();
            case "capnp" -> {
              var projection =
                  new CapnpProjection<SampleSchema.Sample.Reader>(
                      CapnpRecord.PLAN, CsvContract.SCHEMA, (row, index) -> row.getId());
              yield (input, scope) -> projection.borrow(ByteBuffer.wrap(input));
            }
            case "rkyv" -> {
              var backend = new SvmRkyv();
              yield (input, scope) -> backend.borrow(RkyvRecord.PLAN, input, 0, input.length);
            }
            default -> throw new IllegalArgumentException(format);
          };
      for (int i = 0; i < ROWS; i++) inputs[i] = input(format, i);
      retained[0][0] = decode.open(inputs[0], owners[0]);
      retained[1][0] = decode.open(inputs[255], owners[1]);
    } catch (Exception | Error failure) {
      close();
      throw failure;
    }
  }

  private static byte[] input(String format, int id) {
    return switch (format) {
      case "json" -> ("{\"id\":" + id + "}").getBytes(StandardCharsets.UTF_8);
      case "yaml" -> ("id: " + id + "\n").getBytes(StandardCharsets.UTF_8);
      case "csv" -> (id + "\r\n").getBytes(StandardCharsets.UTF_8);
      case "protobuf" ->
          id < 128 ? new byte[] {8, (byte) id} : new byte[] {8, (byte) (id | 128), 1};
      case "bebop" -> little(8).putLong(id).array();
      case "rkyv" -> little(12).putInt(id).putInt(-4).putInt(1).array();
      // One segment, root struct pointer, one data word and one null payload pointer.
      case "capnp" ->
          little(32)
              .putInt(0)
              .putInt(3)
              .putLong(0x0001000100000000L)
              .putLong(id)
              .putLong(0)
              .array();
      default -> throw new IllegalArgumentException(format);
    };
  }

  private static ByteBuffer little(int n) {
    return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);
  }

  public long run(boolean ingest) throws Exception {
    var target = read.getCallTarget();
    long sum = 0;
    for (int i = 0; i < ROWS; i++) {
      if (ingest) {
        try {
          argument[0] = decode.open(inputs[i], scratch);
          sum += (long) target.call(argument);
        } finally {
          argument[0] = null;
          scratch.close();
        }
      } else {
        sum += (long) target.call(retained[i & 1]);
      }
    }
    if (sum != SUM) throw new AssertionError("Plan checksum " + sum);
    return sum;
  }

  /** Checks each ordinal independently before accepting a new producer or plan implementation. */
  public void checkInputs() throws Exception {
    for (int id = 0; id < ROWS; id++) {
      try {
        argument[0] = decode.open(inputs[id], scratch);
        if ((long) read.getCallTarget().call(argument) != id) throw new AssertionError(id);
      } finally {
        argument[0] = null;
        scratch.close();
      }
    }
  }

  public boolean compiled() {
    return read.compiled;
  }

  private static final class Read extends RootNode {
    final boolean vector;
    boolean compiled;
    @Child private DataLibrary data = DataLibrary.factory().createDispatched(1);

    Read(TruffleLanguage<?> language, boolean vector) {
      super(language);
      this.vector = vector;
    }

    @Override
    public Object execute(VirtualFrame frame) {
      if (CompilerDirectives.inCompiledCode()) compiled = true;
      Object row = frame.getArguments()[0];
      if (vector) return ((RkyvVector) row).get(0);
      try {
        return data.readLong(row, 0);
      } catch (UnexpectedResultException failure) {
        throw CompilerDirectives.shouldNotReachHere(failure);
      }
    }
  }

  public void close() throws Exception {
    try {
      owners[0].close();
    } finally {
      try {
        owners[1].close();
      } finally {
        binding.close();
      }
    }
  }
}
