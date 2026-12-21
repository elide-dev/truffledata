package dev.elide.truffledata.tools;

import com.google.errorprone.ErrorProneJavaCompiler;
import com.google.errorprone.scanner.ScannerSupplier;
import dev.elide.trufflecheck.errorprone.*;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;

/** Compile both sides of the Trufflecheck regressions with real Truffle symbols. */
public final class TrufflecheckProbe {
  public static void main(String[] args) {
    check(
        "TruffleMissingBoundary",
        1,
        """
        Probe() { java.util.List.of("host"); }
        long apply(java.util.function.IntBinaryOperator i, java.util.function.LongBinaryOperator l) {
          return i.applyAsInt(1, 2) + l.applyAsLong(3, 4);
        }
        void execute() { java.util.List.of("guest"); }
        """);
    check(
        "TruffleGenericCatch",
        1,
        """
        void good() {
          try {} catch (RuntimeException e) { throw e; } catch (Exception e) {}
        }
        void bad() { try {} catch (Exception e) {} }
        """);
    check(
        "TruffleDslSuppressions",
        1,
        """
        @GeneratedBy(Probe.class) @SuppressWarnings("all") class Generated {}
        @SuppressWarnings("all") class Handwritten {}
        """);
    check(
        "TruffleGuestLoop",
        3,
        """
        boolean executeBoolean() { return false; }
        void run(Probe child) {
          while (child.executeBoolean()) {}
          do {} while (child.executeBoolean());
          for (; child.executeBoolean();) {}
          while (child.executeBoolean()) { com.oracle.truffle.api.TruffleSafepoint.poll(this); }
          for (int i = 0; i < 3; i++) child.executeBoolean();
        }
        """);
    check(
        "TruffleInlinedNodeTarget",
        1,
        """
        @Specialization void run(InlinedBranchProfile profile, Node bound) {
          Runnable bad = () -> profile.enter(this);
          Runnable good = () -> profile.enter(bound);
        }
        """);
    check(
        "TruffleNodeChildren",
        1,
        """
        Node build(Node child, Node[] children) {
          class Local extends Node {
            @Child Node field;
            @Children final Node[] fields;
            { fields = children; }
            Local() { this.field = child; }
            Node bad() { return child; }
          }
          return new Local();
        }
        """);
    check(
        "TruffleMutableNodeField",
        4,
        """
        final int[] first = new int[1], second = new int[1], third = new int[1], fourth = new int[1];
        final int[] fixed = new int[1];
        { fixed[0] = 1; }
        Probe() { java.util.Arrays.fill(fixed, 2); }
        void execute() {
          int[] copy = fixed;
          copy = new int[1];
          System.arraycopy(fixed, 0, copy, 0, 1);
          var alias = first;
          alias[0]++;
          java.util.Arrays.fill(second, 0);
          new Runnable() { public void run() { third[0] = 3; } }.run();
        }
        class Derived extends Probe { void update() { fourth[0] = 1; } }
        """);
  }

  private static void check(String rule, int expected, String body) {
    var compiler =
        new ErrorProneJavaCompiler(
            ScannerSupplier.fromBugCheckerClasses(
                TruffleMissingBoundary.class,
                TruffleGenericCatch.class,
                TruffleDslSuppressions.class,
                TruffleGuestLoop.class,
                TruffleInlinedNodeTarget.class,
                TruffleNodeChildren.class,
                TruffleMutableNodeField.class));
    var diagnostics = new DiagnosticCollector<JavaFileObject>();
    var source =
        new SimpleJavaFileObject(URI.create("string:///Probe.java"), JavaFileObject.Kind.SOURCE) {
          @Override
          public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return """
            import com.oracle.truffle.api.dsl.*;
            import com.oracle.truffle.api.nodes.Node;
            import com.oracle.truffle.api.profiles.InlinedBranchProfile;
            class Probe extends Node {
            """
                + body
                + "}";
          }
        };
    var options =
        List.of(
            "-d",
            System.getenv("TEST_TMPDIR"),
            "-classpath",
            System.getProperty("java.class.path"),
            "-XDcompilePolicy=simple",
            "--should-stop=ifError=FLOW",
            "-proc:none",
            "-XepDisableAllChecks",
            "-Xep:" + rule + ":WARN");
    boolean passed =
        compiler.getTask(null, null, diagnostics, options, null, List.of(source)).call();
    long actual =
        diagnostics.getDiagnostics().stream()
            .filter(d ->
                d.getKind() == Diagnostic.Kind.WARNING
                    || d.getKind() == Diagnostic.Kind.MANDATORY_WARNING)
            .filter(d -> d.getMessage(Locale.ROOT).contains("[" + rule + "]"))
            .count();
    if (!passed || actual != expected) {
      throw new AssertionError(
          rule
              + " expected "
              + expected
              + " warnings, got "
              + actual
              + "\n"
              + diagnostics.getDiagnostics());
    }
  }
}
