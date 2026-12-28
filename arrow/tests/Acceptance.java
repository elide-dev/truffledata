package dev.elide.truffledata.arrow.tests;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.LoopNode;
import com.oracle.truffle.api.nodes.NodeUtil;
import com.oracle.truffle.api.nodes.RootNode;
import dev.elide.truffledata.ReadBooleanNode;
import dev.elide.truffledata.ReadDoubleNode;
import dev.elide.truffledata.ReadLengthNode;
import dev.elide.truffledata.ReadLongNode;
import dev.elide.truffledata.arrow.Arrow;
import dev.elide.truffledata.arrow.ArrowBatch;
import dev.elide.truffledata.arrow.ArrowColumn;
import dev.elide.truffledata.arrow.ArrowRow;
import dev.elide.truffledata.arrow.SvmArrow;
import dev.elide.truffledata.truffle.TruffleData;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import org.graalvm.polyglot.Context;

/** Exercise the linked codec, then require compiled typed reads and guest array access. */
public final class Acceptance {
  private static void check(boolean ok, String reason) {
    if (!ok) throw new AssertionError(reason);
  }

  public static void main(String[] args) {
    run(new Arrow(new SvmArrow()), true);
  }

  static void run(Arrow codec, boolean nativeImage) {
    byte[] bytes =
        codec.encode(
            ArrowColumn.longs("id", new long[] {10, 20}),
            ArrowColumn.doubles("price", new double[] {1.5, 2.5}),
            ArrowColumn.booleans("active", new boolean[] {true, false}),
            ArrowColumn.strings("name", new String[] {"x", "🍎"}),
            ArrowColumn.binary("data", new byte[][] {{-1}, {4, 5}}));
    try {
      codec.borrow(Arrays.copyOf(bytes, bytes.length - 9));
      throw new AssertionError("Truncated body accepted");
    } catch (IllegalArgumentException expected) {
      // A failed decode must leave the session reusable.
    }
    ArrowRow stale;
    try (var a = codec.borrow(bytes);
        var b = codec.decode(codec.encode(a));
        var context =
            Context.newBuilder("arrow-test")
                .allowExperimentalOptions(true)
                .option("engine.BackgroundCompilation", "false")
                .option("engine.CompilationFailureAction", "Throw")
                .option("compiler.TreatPerformanceWarningsAsErrors", "all")
                .option("compiler.MaximumGraalGraphSize", "10000")
                .build()) {
      check(a.schema() == b.schema(), "Schema identity");
      stale = a.row(0);
      context.initialize("arrow-test");
      context.enter();
      try {
        measure(new Reads(false), new ArrowRow[] {stale, b.row(1)}, 37, nativeImage);
        measure(
            new Reads(true),
            new Object[] {TruffleData.guest(a), TruffleData.guest(b)},
            259,
            nativeImage);
      } finally {
        context.leave();
      }
    }
    try {
      stale.read(0);
      throw new AssertionError("Closed row accepted");
    } catch (IllegalStateException expected) {
      System.out.println("Arrow IPC compiled reads passed");
    }
  }

  private static void measure(Reads root, Object values, long pairSum, boolean nativeImage) {
    var target = root.getCallTarget();
    for (int i = 0; i < 200 && !root.compiled; i++) target.call(values, 100_000);
    check(root.compiled, "No compiled Arrow reads");
    check(NodeUtil.countNodes(root) <= 256, "Arrow AST budget");
    var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    check(bean.isThreadAllocatedMemorySupported(), "Allocation counter unavailable");
    bean.setThreadAllocatedMemoryEnabled(true);
    long id = Thread.currentThread().threadId();
    Object[] args = {values, 1_000_000};
    long before = bean.getThreadAllocatedBytes(id);
    long sum = (long) target.call(args);
    long allocated = bean.getThreadAllocatedBytes(id) - before;
    check(sum == pairSum * 500_000L, "Compiled Arrow checksum " + sum);
    check(allocated >= 0, "Invalid Arrow allocation count");
    if (nativeImage) check(allocated <= 50_000, "Arrow read allocation " + allocated);
    System.out.println("Arrow guest=" + root.guest + " compiled B/read=" + allocated / 1e6);
  }

  private static final class Reads extends RootNode {
    @Child private ReadLongNode ids = ReadLongNode.create();
    @Child private ReadDoubleNode prices = ReadDoubleNode.create();
    @Child private ReadBooleanNode flags = ReadBooleanNode.create();
    @Child private ReadLengthNode lengths = ReadLengthNode.create();
    @Child private InteropLibrary batches = InteropLibrary.getFactory().createDispatched(3);
    @Child private InteropLibrary rows = InteropLibrary.getFactory().createDispatched(3);
    @Child private InteropLibrary binary = InteropLibrary.getFactory().createDispatched(3);
    private final boolean guest;
    private boolean compiled;

    Reads(boolean guest) {
      super(TestLanguage.current());
      this.guest = guest;
    }

    @Override
    public Object execute(VirtualFrame frame) {
      Object[] values = (Object[]) frame.getArguments()[0];
      int n = (int) frame.getArguments()[1];
      long sum = 0;
      for (int i = 0; i < n; i++) {
        Object value = values[i & 1];
        if (guest) {
          try {
            Object row = batches.readArrayElement(value, i & 1);
            Object data = rows.readArrayElement(row, 4);
            sum += (long) binary.readArrayElement(data, 0);
          } catch (InteropException failure) {
            throw CompilerDirectives.shouldNotReachHere(failure);
          }
        } else {
          sum +=
              ids.execute(value, 0)
                  + (long) prices.execute(value, 1)
                  + (flags.execute(value, 2) ? 1 : 0)
                  + lengths.execute(value, 3);
        }
      }
      if (CompilerDirectives.inInterpreter()) LoopNode.reportLoopCount(this, n);
      compiled |= CompilerDirectives.inCompiledCode();
      return sum;
    }
  }
}
