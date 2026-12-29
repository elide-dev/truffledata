import static dev.elide.bemo.transport.TransportNative.*;
import static java.nio.charset.StandardCharsets.US_ASCII;

import dev.elide.bemo.transport.TransportNative;
import dev.elide.truffledata.grpc.GrpcHttp2;
import io.grpc.Status;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Loopback example. One driver thread owns every Bemo handle and HTTP/2 stream. */
final class BemoHttp2 implements AutoCloseable {
  private static final int BATCH = 64;
  private final TransportNative api;
  private final GrpcHttp2 router;
  private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<>();
  private final Map<Long, Call> calls = new HashMap<>();
  private final Set<Long> sockets = new HashSet<>();
  private long owner, driver, batch, scratch, address, tls, listener;

  BemoHttp2(TransportNative api, GrpcHttp2 router) {
    this.api = api;
    this.router = router;
  }

  private static long handle(long value) {
    if (value == 0) throw new IllegalStateException("Bemo handle unavailable");
    return value;
  }

  private static void check(int result) {
    if (result != 0) throw new IllegalStateException("Bemo status " + result);
  }

  int listen(Path cert, Path key) throws Exception {
    if (!api.supportsHttp2Trailers()) throw new IllegalStateException("HTTP/2 trailers required");
    owner = handle(api.ownerNew(16 << 20));
    batch = handle(api.bufferNew(owner, 40 * BATCH));
    scratch = handle(api.bufferNew(owner, 256));
    address = api.bufferAddress(scratch);
    driver = handle(api.driverNew(owner, 0, BATCH));
    long[] inputs = new long[4];
    try {
      byte[][] data = {
        Files.readAllBytes(cert), Files.readAllBytes(key), {2, 'h', '2'}, new byte[24]
      };
      ByteBuffer.wrap(data[3])
          .order(ByteOrder.nativeOrder())
          .put(new byte[] {127, 0, 0, 1})
          .putShort(18, (short) 4);
      for (int i = 0; i < inputs.length; i++) {
        inputs[i] = handle(api.bufferNew(owner, data[i].length));
        api.bufferView(inputs[i]).put(data[i]);
        check(api.bufferFreeze(inputs[i], data[i].length));
      }
      tls = handle(api.tlsServer(owner, inputs[0], inputs[1], inputs[2]));
      listener = handle(api.socketListen(owner, driver, inputs[3], 32, 1));
    } finally {
      for (long id : inputs) if (id != 0) api.bufferRelease(id);
    }
    check(api.socketAddress(driver, listener, 0, scratch));
    handle(api.socketAccept(owner, driver, listener));
    return Short.toUnsignedInt(api.bufferView(scratch).order(ByteOrder.nativeOrder()).getShort(16));
  }

  void serve(Future<?> client) throws Exception {
    var events = api.bufferView(batch).order(ByteOrder.nativeOrder());
    while (!client.isDone()) {
      for (int i = 0; i < BATCH; i++) {
        Runnable task = tasks.poll();
        if (task == null) break;
        task.run();
      }
      for (Call c : List.copyOf(calls.values())) c.checkDeadline();
      int n = api.driverPoll(driver, tasks.isEmpty() ? 1_000_000L : 0, batch, BATCH);
      if (n < 0) check(n);
      for (int i = 0; i < n; i++) {
        int off = 40 * i;
        event(
            events.getLong(off),
            events.getLong(off + 8),
            events.getLong(off + 16),
            events.getLong(off + 24),
            events.getInt(off + 32));
      }
    }
    client.get();
  }

  private void event(long op, long socket, long id, long result, int kind) {
    if (kind == 2) {
      if (result == 0 && id != 0) {
        if (api.socketAdopt(owner, driver, id) != 0) api.socketDiscard(id);
        else {
          sockets.add(id);
          check(api.socketHttpTls(owner, driver, id, owner, 16384, tls));
        }
      }
      handle(api.socketAccept(owner, driver, listener));
    } else if (kind == EVENT_CLOSED) {
      sockets.remove(socket);
      for (Call c : List.copyOf(calls.values())) if (c.socket == socket) c.close();
    } else if (kind == EVENT_REQUEST) {
      var c = new Call(socket, id);
      calls.put(id, c);
      c.open();
    } else {
      var c = calls.get(id);
      if (kind == EVENT_BODY) {
        if (c == null || c.finishing) api.httpSegmentRelease(driver, op);
        else {
          c.segments.add(op);
          c.read();
        }
      } else if (c != null) {
        if (kind == EVENT_RESET || result < 0) c.close();
        else if (kind == EVENT_BODY_END) {
          c.ended = true;
          c.read();
        } else if (kind == EVENT_PART_SENT) c.sent.remove().run();
      }
    }
  }

  private final class Call implements GrpcHttp2.Transport {
    final long socket, id;
    final Queue<Long> segments = new ArrayDeque<>();
    final Queue<Runnable> sent = new ArrayDeque<>();
    final long start = System.nanoTime();
    long timeout = Long.MAX_VALUE;
    GrpcHttp2.Stream stream;
    boolean ended, finishing, closed;
    ByteBuffer pending;

    Call(long socket, long id) {
      this.socket = socket;
      this.id = id;
    }

    String view(int kind, int index) {
      check(api.httpView(id, kind, index, address));
      return new String(
          api.bytes(api.getLong(address), Math.toIntExact(api.getLong(address + 8))), US_ASCII);
    }

    void open() {
      if (api.httpVersion(id) != 2) {
        close();
        return;
      }
      ended = (api.getByte(id + 31) & EXCHANGE_FLAG_BODY) == 0;
      var headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
      for (int i = 0; i < api.httpHeaderCount(id); i++)
        headers.put(view(VIEW_HEADER_NAME, i), view(VIEW_HEADER_VALUE, i));
      String path = view(VIEW_PATH, 0);
      boolean valid =
          api.httpMethod(id) == 2
              && Set.of("application/grpc", "application/grpc+proto")
                  .contains(headers.getOrDefault("content-type", ""))
              && headers.getOrDefault("grpc-encoding", "identity").equals("identity");
      field("content-type", "application/grpc", false);
      sent.add(() -> {});
      if (!valid) {
        finish(Status.Code.UNIMPLEMENTED);
        return;
      }
      try {
        if (headers.containsKey("grpc-timeout"))
          timeout = timeoutNanos(headers.get("grpc-timeout"));
      } catch (IllegalArgumentException bad) {
        finish(Status.Code.INVALID_ARGUMENT);
        return;
      }
      stream = router.open(path, this);
      read();
    }

    void checkDeadline() {
      if (!finishing && System.nanoTime() - start >= timeout) {
        stream.reset();
        finish(Status.Code.DEADLINE_EXCEEDED);
      }
    }

    void field(String name, String value, boolean last) {
      var buf = api.bufferView(scratch).order(ByteOrder.nativeOrder());
      buf.putLong(address + 32)
          .putLong(name.length())
          .putLong(address + 32 + name.length())
          .putLong(value.length())
          .put(name.getBytes(US_ASCII))
          .put(value.getBytes(US_ASCII));
      check(
          api.httpRespond(
              driver,
              id,
              last ? 0 : 200,
              address,
              1,
              0,
              last ? 0 : -1L,
              last ? RESPOND_TRAILERS : RESPOND_STREAM | RESPOND_DUPLEX));
    }

    public void execute(Runnable task) {
      tasks.add(() -> {
        if (!closed) task.run();
      });
    }

    public void read() {
      if (finishing || stream == null) return;
      while (!segments.isEmpty() && stream.wantsInput()) {
        long segment = segments.element();
        if (pending == null)
          pending = api.memory(api.getLong(segment), Math.toIntExact(api.getLong(segment + 8)));
        stream.data(pending);
        if (pending.hasRemaining()) return;
        pending = null;
        check(api.httpSegmentRelease(driver, segments.remove()));
      }
      if (ended && segments.isEmpty()) stream.end();
    }

    public void write(byte[] bytes) {
      long buffer = handle(api.bufferNew(owner, bytes.length));
      try {
        api.bufferView(buffer).put(bytes);
        check(api.bufferFreeze(buffer, bytes.length));
        check(api.httpChunkSend(driver, id, buffer, bytes.length, CHUNK_RETAIN));
        sent.add(stream::written);
      } finally {
        api.bufferRelease(buffer);
      }
    }

    public void finish(Status.Code code) {
      if (finishing) return;
      finishing = true;
      field("grpc-status", Integer.toString(code.value()), true);
      sent.add(this::close);
    }

    void close() {
      if (closed) return;
      closed = true;
      calls.remove(id);
      if (stream != null) stream.reset();
      pending = null;
      while (!segments.isEmpty()) api.httpSegmentRelease(driver, segments.remove());
      api.httpFree(driver, id);
    }
  }

  public void close() {
    for (Call c : List.copyOf(calls.values())) c.close();
    if (driver != 0) {
      for (long socket : sockets) api.socketClose(driver, socket);
      if (listener != 0) api.socketClose(driver, listener);
      api.httpRetire(driver);
      long deadline = System.nanoTime() + 5_000_000_000L;
      int rc;
      while ((rc = api.driverRelease(driver)) == -2) {
        if (System.nanoTime() - deadline >= 0)
          throw new IllegalStateException("driver retirement timeout");
        api.driverPoll(driver, 1_000_000L, batch, BATCH);
      }
      check(rc);
    }
    if (tls != 0) api.tlsContextRelease(tls);
    if (scratch != 0) api.bufferRelease(scratch);
    if (batch != 0) api.bufferRelease(batch);
    if (owner != 0) {
      if (api.ownerUsed(owner) != 0) throw new IllegalStateException("Bemo storage leak");
      check(api.ownerRelease(owner));
    }
  }

  private static long timeoutNanos(CharSequence header) {
    int digits = header.length() - 1;
    if (digits < 1 || digits > 8) throw new IllegalArgumentException();
    long value = 0;
    for (int i = 0; i < digits; i++) {
      int digit = header.charAt(i) - '0';
      if (digit < 0 || digit > 9) throw new IllegalArgumentException();
      value = value * 10 + digit;
    }
    return switch (header.charAt(digits)) {
      case 'n' -> value;
      case 'u' -> TimeUnit.MICROSECONDS.toNanos(value);
      case 'm' -> TimeUnit.MILLISECONDS.toNanos(value);
      case 'S' -> TimeUnit.SECONDS.toNanos(value);
      case 'M' -> TimeUnit.MINUTES.toNanos(value);
      case 'H' -> TimeUnit.HOURS.toNanos(value);
      default -> throw new IllegalArgumentException();
    };
  }
}
