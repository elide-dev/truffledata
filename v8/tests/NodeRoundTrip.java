import dev.elide.truffledata.v8.V8;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

/** Local Node oracle bridge, one base64-encoded structured clone per line. */
class NodeRoundTrip {
  public static void main(String[] args) throws Exception {
    var plan =
        V8.Plan.compile(
            List.of("shared", "view", "backing", "sparse", "values", "map", "set", "self"),
            V8.Budget.DEFAULT);
    var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
    int line = 0;
    for (String encoded; (encoded = input.readLine()) != null; line++) {
      try {
        byte[] wire = Base64.getDecoder().decode(encoded);
        byte[] output = plan.encode(plan.decode(wire));
        if (!Arrays.equals(output, V8.encode(V8.decode(wire))))
          throw new AssertionError("V8 plan disagrees with runtime codec at trial " + line);
        System.out.println(Base64.getEncoder().encodeToString(output));
      } catch (RuntimeException e) {
        throw new AssertionError("V8 oracle trial " + line, e);
      }
    }
  }
}
