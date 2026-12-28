package dev.elide.truffledata.tape;

import static dev.elide.truffledata.tape.TapeReader.*;
import static org.junit.jupiter.api.Assertions.*;

import com.oracle.truffle.api.Assumption;
import dev.elide.truffledata.truffle.TruffleTape;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Retain contracts of {@link TapeSession} for documents lent by a stream: a {@link
 * TapeStream#retain()} that arrives while a pinned export walks the streamed lend must refuse
 * (throw the pin guard) without discarding the streamed-borrow tracking, so the borrow is still
 * ended by a later call and the session stays safe to use. Uses the same fake-{@link
 * TapeSession.Backend} pattern as {@link TapeSessionCloseTest}; storage is a hand-built heap tape
 * so the walk keeps reading live words after the refused retain.
 *
 * <p>The hazard under test: {@link TapeSession#retainStreamed} previously cleared {@code
 * streamed}/{@code streamedBy} before calling {@code lent.end()}. When the pin guard refused the
 * end (an export walk held the borrow open), the live borrow was left permanently untracked: no
 * later call ever ended it, a retried {@code retain()} failed with "No … stream document to
 * retain", stale views kept passing liveness checks, and {@link TapeSession#close()} released the
 * session beneath the still-running walk. The fix mirrors {@code endStreamed}: end first, then
 * clear the tracking only if the end returned normally.
 */
class TapeSessionRetainPinnedTest {
  /**
   * A backend whose {@code retain()} detaches the borrowed document into an independently owned
   * heap copy (a confined {@link Owner}), so the retained message survives ending the borrow and
   * outlives the session. {@code release()} and {@code reset()} count the calls the assertions
   * depend on; {@code streamRelease} is a no-op because the test registers its stream.
   */
  private static final class RetainingBackend extends TapeSession.Backend<TapeOwner> {
    final HeapTape tape;
    int releases;
    int resets;

    RetainingBackend(HeapTape tape) {
      this.tape = tape;
    }

    @Override
    protected TapeBorrow borrow() {
      return new TapeBorrow(tape, TapeFormat.of("JSON"));
    }

    @Override
    protected TapeOwner retain() {
      return new Owner(HeapTape.copy(tape, 0), TapeFormat.of("JSON"));
    }

    @Override
    protected void reset() {
      resets++;
    }

    @Override
    protected void release() {
      releases++;
    }

    @Override
    protected void decode(byte[] data, int offset, int length, int encoding, TapeTextArena text) {
      throw new AssertionError("decode bytes");
    }

    @Override
    protected void decode(java.lang.foreign.MemorySegment data, long length) {
      throw new AssertionError("decode segment");
    }

    @Override
    protected TapeTextArena textArena(byte[] array) {
      throw new AssertionError("textArena");
    }

    @Override
    protected long streamCreate(int maxDocumentBytes, int growth) {
      throw new AssertionError("streamCreate");
    }

    @Override
    protected int streamFeed(long stream, byte[] data, int offset, int length) {
      throw new AssertionError("streamFeed bytes");
    }

    @Override
    protected long streamFeed(long stream, java.lang.foreign.MemorySegment data) {
      throw new AssertionError("streamFeed segment");
    }

    @Override
    protected void streamFinish(long stream) {
      throw new AssertionError("streamFinish");
    }

    @Override
    protected int streamNext(long stream) {
      throw new AssertionError("streamNext");
    }

    @Override
    protected void streamRelease(long stream) {
      // Registered so close() closes the stream; this backend owns no native stream handle.
    }
  }

  /** A confined owner of an independent heap tape copy; it has no closed path in this test. */
  private static final class Owner extends TapeOwner {
    private final TapeFormat format;

    Owner(TapeReader tape, TapeFormat format) {
      super(tape, Thread.currentThread());
      this.format = checkFormat(tape, format);
    }

    @Override
    public TapeFormat format() {
      return format;
    }

    @Override
    protected boolean alwaysValid() {
      return true;
    }

    @Override
    protected long lexical(long node) {
      return tape.span(node);
    }

    @Override
    protected byte lexicalByte(long offset) {
      return tape.inputByte(offset);
    }
  }

  /** {"n":42,"s":"A"}: two keys, a signed wide long, and an owned string ("A" in the pool). */
  private static HeapTape document() {
    byte[] input = "{\"n\":42,\"s\":\"\\u0041\"}".getBytes(StandardCharsets.UTF_8);
    long[] words = {
      w(9, WIDE, 2, 8),
      0,
      w(7, ASCII | KEY, 1, 2),
      w(3, WIDE, 2, 5),
      42,
      w(7, ASCII | KEY, 1, 9),
      w(7, ASCII | OWNED | WIDE, 1, 0),
      (12L << 32) | 8,
    };
    return new HeapTape(words, new byte[] {'A'}, input, new long[0], new int[0], 0);
  }

  private static long w(int kind, long flags, int field, long low) {
    return ((long) kind << 60) | flags | ((long) field << 32) | low;
  }

  /** A session over the retaining backend; {@code checkStatus} is unused and asserts if reached. */
  private static TapeSession<TapeOwner> session(RetainingBackend backend) {
    return new TapeSession<>("JSON", 1L << 20, backend) {
      @Override
      protected void checkStatus(int status) {
        throw new AssertionError("unexpected status " + status);
      }
    };
  }

  /**
   * A registered stream with a non-zero handle so the public {@link TapeStream#retain()} reaches
   * {@link TapeSession#retainStreamed} rather than failing the closed-handle check; its native
   * handle is freeing nothing ({@link RetainingBackend#streamRelease}).
   */
  private static TapeStream<TapeOwner> stream(TapeSession<TapeOwner> open) {
    return open.register(new TapeStream<>(open, 1L, 0) {});
  }

  /**
   * A retain during a pinned export walk is refused by the pin guard, leaves the streamed borrow
   * tracked (no reset, no release, the liveness assumption stays valid and the walk drains over
   * live storage), and a retried retain after the walk succeeds: the end now runs, the borrow is
   * invalidated, the lent view fails, and the detached message owns its storage. This is the direct
   * regression for the ordering fix: with the pre-fix clear-before-end, the refused retain
   * discarded the tracking, so the retry failed with "No JSON stream document to retain" and the
   * borrow stayed open forever.
   */
  @Test
  void retainDuringPinnedExportRefusesStaysTrackedAndRetriesAfterWalk() {
    RetainingBackend backend = new RetainingBackend(document());
    TapeSession<TapeOwner> session = session(backend);
    TapeStream<TapeOwner> stream = stream(session);
    TapeValue root = session.lendStreamed(session.guard(), stream);
    Assumption alive = TruffleTape.assumption(root.owner());

    List<String> events = new ArrayList<>();
    IllegalStateException[] refused = new IllegalStateException[1];
    root.export(
        new TapeSink() {
          @Override
          public void beginObject(long members) {
            events.add("begin:" + members);
          }

          @Override
          public void key(TapeText name) {
            events.add("key:" + name.toJavaString());
          }

          @Override
          public void longValue(long value) {
            events.add("long:" + value);
            refused[0] =
                assertThrows(IllegalStateException.class, stream::retain, "retain under the walk");
          }

          @Override
          public void stringValue(TapeText text) {
            events.add("string:" + text.toJavaString());
          }

          @Override
          public void end() {
            events.add("end");
          }

          @Override
          public void beginArray(long elements) {
            events.add("beginArray:" + elements);
          }

          @Override
          public void nullValue() {}

          @Override
          public void booleanValue(boolean value) {}

          @Override
          public void unsignedValue(long value) {}

          @Override
          public void doubleValue(double value) {}

          @Override
          public void decimalValue(TapeText text) {}
        });

    // The refusal is the pin guard, not a retain-path artifact.
    assertNotNull(refused[0], "retain threw inside the walk");
    assertEquals("JSON message is being exported", refused[0].getMessage());

    // The walk drained past the refused retain: it kept reading the (live) tape.
    assertEquals(List.of("begin:2", "key:n", "long:42", "key:s", "string:A", "end"), events);

    // The streamed borrow was not ended or reset under the walk, and the session was not released.
    assertEquals(0, backend.resets, "reset() ran during a refused retain");
    assertEquals(0, backend.releases, "release() ran during a refused retain");

    // The streamed borrow is still tracked and open: its liveness assumption was never invalidated.
    assertTrue(alive.isValid(), "borrow assumption invalidated by a refused retain");
    assertEquals(TapeValue.Kind.OBJECT, root.kind(), "lent view is still readable");
    TruffleTape.createCheckOpenNode().execute(root.owner());

    // The retry succeeds once the walk has ended: the streamed borrow is still tracked, so the end
    // now runs and the document is detached into an owned message.
    TapeOwner retained = stream.retain();
    assertEquals(0, backend.resets, "retain() moves ownership; it does not reset the session");

    // The streamed borrow is ended by the retry: views of the lent root fail afterwards.
    assertFalse(alive.isValid(), "the retry retain invalidated the borrow assumption");
    assertThrows(IllegalStateException.class, root::kind, "lent view fails after the retry retain");

    // The retained message owns its storage independently and reads the document's values.
    assertEquals(TapeValue.Kind.OBJECT, retained.root().kind());
    assertEquals(42, retained.root().member("n").longValue(), "retained message reads n");
    assertEquals("A", retained.root().member("s").stringValue(), "retained message reads s");

    // The session is still usable and closes exactly once.
    session.close();
    assertEquals(1, backend.releases, "the later close released the backend once");
    assertEquals(0, backend.resets, "no reset ran on a session with no streamed borrow left");
    assertThrows(IllegalStateException.class, () -> session.guard(), "session closed");
  }

  /**
   * A retain with a streamed lend but no export in progress ends the borrow and detaches an owned
   * message; the lent view fails afterwards. This is the control for the pinned path: the same
   * retain, when the walk holds the borrow, must refuse instead. It also guards against a fix that
   * broke the happy path (e.g. by always refusing, or by failing to clear the tracking on success).
   */
  @Test
  void retainWithoutExportEndsBorrowAndProducesOwnedMessage() {
    RetainingBackend backend = new RetainingBackend(document());
    TapeSession<TapeOwner> session = session(backend);
    TapeStream<TapeOwner> stream = stream(session);
    TapeValue root = session.lendStreamed(session.guard(), stream);
    Assumption alive = TruffleTape.assumption(root.owner());
    assertEquals(TapeValue.Kind.OBJECT, root.kind());

    TapeOwner retained = stream.retain();

    // The borrow was ended (not reset), the lent view fails, and the message owns its storage.
    assertEquals(0, backend.resets, "retain() moves ownership; it does not reset");
    assertFalse(alive.isValid(), "retain invalidated the borrow assumption");
    assertThrows(IllegalStateException.class, root::kind, "lent view fails after retain");
    assertEquals(42, retained.root().member("n").longValue(), "retained message reads n");
    assertEquals("A", retained.root().member("s").stringValue(), "retained message reads s");

    session.close();
    assertEquals(1, backend.releases, "close released the backend once");
    assertEquals(0, backend.resets, "no streamed borrow to reset on close");
    assertThrows(IllegalStateException.class, () -> session.guard(), "session closed");
  }

  /**
   * A close that arrives while an export walks a streamed lend must refuse even when a retain has
   * already been refused on the same walk: the refused retain must not have discarded the streamed
   * tracking, so {@code close()}'s {@code endStreamed} still retries the end and the pin guard
   * refuses before the release. With the pre-fix ordering the refused retain cleared the tracking,
   * so {@code close()} no-op'd the end and released the native session beneath the still-running
   * walk (the use-after-free scenario on SVM).
   */
  @Test
  void refusedRetainKeepsBorrowTrackedSoCloseRefusesUnderTheWalk() {
    RetainingBackend backend = new RetainingBackend(document());
    TapeSession<TapeOwner> session = session(backend);
    TapeStream<TapeOwner> stream = stream(session);
    TapeValue root = session.lendStreamed(session.guard(), stream);
    Assumption alive = TruffleTape.assumption(root.owner());

    List<String> events = new ArrayList<>();
    IllegalStateException[] retainRefused = new IllegalStateException[1];
    IllegalStateException[] closeRefused = new IllegalStateException[1];
    root.export(
        new TapeSink() {
          @Override
          public void beginObject(long members) {
            events.add("begin:" + members);
          }

          @Override
          public void key(TapeText name) {
            events.add("key:" + name.toJavaString());
          }

          @Override
          public void longValue(long value) {
            events.add("long:" + value);
            // First the retain is refused; then a close on the same walk must be refused too,
            // because the streamed borrow is still tracked and pinned open.
            retainRefused[0] =
                assertThrows(IllegalStateException.class, stream::retain, "retain under the walk");
            closeRefused[0] =
                assertThrows(IllegalStateException.class, session::close, "close under the walk");
          }

          @Override
          public void stringValue(TapeText text) {
            events.add("string:" + text.toJavaString());
          }

          @Override
          public void end() {
            events.add("end");
          }

          @Override
          public void beginArray(long elements) {
            events.add("beginArray:" + elements);
          }

          @Override
          public void nullValue() {}

          @Override
          public void booleanValue(boolean value) {}

          @Override
          public void unsignedValue(long value) {}

          @Override
          public void doubleValue(double value) {}

          @Override
          public void decimalValue(TapeText text) {}
        });

    // Both the retain and the close are the pin guard's refusal.
    assertNotNull(retainRefused[0], "retain threw inside the walk");
    assertEquals("JSON message is being exported", retainRefused[0].getMessage());
    assertNotNull(closeRefused[0], "close threw inside the walk");
    assertEquals("JSON message is being exported", closeRefused[0].getMessage());

    // The walk drained past both refusals: it kept reading the (live) tape.
    assertEquals(List.of("begin:2", "key:n", "long:42", "key:s", "string:A", "end"), events);

    // Neither the borrow nor the session was torn down under the walk.
    assertEquals(0, backend.resets, "reset() ran during the pinned walk");
    assertEquals(0, backend.releases, "release() ran beneath the still-running walk");

    // The streamed borrow is still tracked and open.
    assertTrue(alive.isValid(), "borrow assumption invalidated by the refused retain/close");
    assertEquals(TapeValue.Kind.OBJECT, root.kind(), "lent view is still readable");

    // The session is still usable: a retry retain ends the borrow and detaches the message.
    TapeOwner retained = stream.retain();
    assertFalse(alive.isValid(), "the retry retain invalidated the borrow assumption");
    assertEquals(42, retained.root().member("n").longValue(), "retained message reads n");

    session.close();
    assertEquals(1, backend.releases, "the later close released the backend once");
    assertThrows(IllegalStateException.class, () -> session.guard(), "session closed");
  }

  /**
   * After a refused retain the streamed borrow stays tracked, so the next session call (here {@link
   * TapeSession#criticalDecodes()} through {@link TapeSession#check()}/{@code endStreamed}) retries
   * and completes the end: the borrow's liveness assumption is invalidated, the lent view fails,
   * and the backend is reset exactly once. With the pre-fix clear-before-end, the tracking was
   * gone, so {@code endStreamed} no-op'd forever, the borrow was never ended, and stale views of
   * the lent document kept passing liveness checks (and, against a rebinding shared reader, kept
   * reading later documents' bytes with no exception).
   */
  @Test
  void refusedRetainLeavesBorrowTrackedSoNextSessionCallEndsIt() {
    RetainingBackend backend = new RetainingBackend(document());
    TapeSession<TapeOwner> session = session(backend);
    TapeStream<TapeOwner> stream = stream(session);
    TapeValue root = session.lendStreamed(session.guard(), stream);
    Assumption alive = TruffleTape.assumption(root.owner());

    List<String> events = new ArrayList<>();
    root.export(
        new TapeSink() {
          @Override
          public void beginObject(long members) {
            events.add("begin:" + members);
          }

          @Override
          public void key(TapeText name) {
            events.add("key:" + name.toJavaString());
          }

          @Override
          public void longValue(long value) {
            events.add("long:" + value);
            IllegalStateException refused =
                assertThrows(IllegalStateException.class, stream::retain, "retain under the walk");
            assertEquals("JSON message is being exported", refused.getMessage());
          }

          @Override
          public void stringValue(TapeText text) {
            events.add("string:" + text.toJavaString());
          }

          @Override
          public void end() {
            events.add("end");
          }

          @Override
          public void beginArray(long elements) {
            events.add("beginArray:" + elements);
          }

          @Override
          public void nullValue() {}

          @Override
          public void booleanValue(boolean value) {}

          @Override
          public void unsignedValue(long value) {}

          @Override
          public void doubleValue(double value) {}

          @Override
          public void decimalValue(TapeText text) {}
        });

    assertEquals(List.of("begin:2", "key:n", "long:42", "key:s", "string:A", "end"), events);
    assertEquals(0, backend.resets, "no reset ran during the pinned walk");
    assertTrue(alive.isValid(), "borrow still tracked after the walk");

    // The next session call retries the end it could not run during the walk.
    assertEquals(0L, session.criticalDecodes(), "session usable after the walk");
    assertEquals(1, backend.resets, "the post-walk call ended the streamed borrow");
    assertFalse(alive.isValid(), "the post-walk call invalidated the borrow assumption");
    assertThrows(IllegalStateException.class, root::kind, "lent view fails after the session call");

    // No streamed borrow is tracked anymore, so close releases exactly once with no reset.
    session.close();
    assertEquals(1, backend.releases, "close released the backend once");
    assertEquals(1, backend.resets, "no second reset on close (borrow already ended)");
    assertThrows(IllegalStateException.class, () -> session.guard(), "session closed");
  }
}
