package eu.wohlben.qits.runner.toolkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.RunnerMessage;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Large messages from the host (qits-3371). The host's {@code estate} holds every lease that is not
 * ENDED with its full spec, and grew past Vert.x's default 256 KiB on a busy target. The client
 * dropped it, kept the connection, and logged only at DEBUG: the runner heard nothing for hours. A
 * real local server stands in for the host here, splitting its messages into frames as the host's
 * Vert.x does.
 */
class ControlSocketMessageSizeTest {

  private final Vertx vertx = Vertx.vertx();
  private final List<ServerWebSocket> sessions = new CopyOnWriteArrayList<>();
  private final List<RunnerMessage> received = new CopyOnWriteArrayList<>();
  private final AtomicInteger closes = new AtomicInteger();
  /** The receive-error WARNs; the "lost its connection" line that follows each is not counted. */
  private final List<String> warnings = new CopyOnWriteArrayList<>();
  private final Handler warningLines =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          String line = formatted(record);
          if (record.getLevel().intValue() >= Level.WARNING.intValue()
              && line.contains("failed to receive")) {
            warnings.add(line);
          }
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  private ControlSocket<Toy.Message> socket;

  @BeforeEach
  void dial() throws Exception {
    java.util.logging.Logger.getLogger(ControlSocket.class.getName()).addHandler(warningLines);
    HttpServer server =
        vertx
            .createHttpServer()
            .webSocketHandler(sessions::add)
            .listen(0)
            .toCompletionStage()
            .toCompletableFuture()
            .get(10, TimeUnit.SECONDS);
    socket =
        new ControlSocket<>(
            vertx,
            "toy runner",
            "ws://localhost:" + server.actualPort() + "/toy/socket",
            () -> Future.succeededFuture("token"),
            new RunnerSettings.Timing(0, 10, 100, 30_000, 300_000, 5),
            Toy.codec(),
            new ControlSocket.Listener() {
              @Override
              public void onConnected() {}

              @Override
              public void onMessage(RunnerMessage message) {
                received.add(message);
              }

              @Override
              public void onClosed() {
                closes.incrementAndGet();
              }
            });
    socket.start();
    awaitTrue(() -> sessions.size() == 1);
  }

  @AfterEach
  void close() throws Exception {
    java.util.logging.Logger.getLogger(ControlSocket.class.getName()).removeHandler(warningLines);
    socket.stop().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  @Test
  void messagesOf300KbAnd2MbArriveIntactOnTheSameConnection() throws Exception {
    String mid = "a".repeat(300 * 1024);
    String big = "b".repeat(2 * 1024 * 1024);

    send(sessions.get(0), mid);
    send(sessions.get(0), big);

    awaitTrue(() -> received.size() == 2);
    assertEquals(List.of(new Toy.Take(mid), new Toy.Take(big)), received);
    assertEquals(1, sessions.size(), "the connection was kept");
    assertEquals(0, closes.get());
    assertEquals(List.of(), warnings);
  }

  @Test
  void aMessageOverTheLimitIsWarnedOnceAMinuteAndTheSocketReconnectsAndKeepsWorking()
      throws Exception {
    String tooBig = "c".repeat(ControlSocket.MAX_MESSAGE_BYTES);

    send(sessions.get(0), tooBig);

    awaitTrue(() -> sessions.size() == 2);
    awaitTrue(() -> sessions.get(0).isClosed());
    assertEquals(1, closes.get());
    assertEquals(1, warnings.size(), warnings::toString);
    String line = warnings.get(0);
    assertTrue(line.contains("toy runner"), line);
    assertTrue(line.contains("the message limit is " + ControlSocket.MAX_MESSAGE_BYTES), line);
    assertTrue(line.contains("closing it to reconnect"), line);

    send(sessions.get(1), "small");
    awaitTrue(() -> received.size() == 1);
    assertEquals(List.of(new Toy.Take("small")), received);

    send(sessions.get(1), tooBig);

    awaitTrue(() -> sessions.size() == 3);
    assertEquals(1, warnings.size(), "a second error within the minute is not logged again");

    send(sessions.get(2), "still small");
    awaitTrue(() -> received.size() == 2);
    assertEquals(new Toy.Take("still small"), received.get(1));
  }

  /**
   * A {@code take} frame whose item id is {@code itemId}: as large as the id is. A write the runner
   * cuts short by closing is fine; the assertions read what the runner did.
   */
  private static void send(ServerWebSocket session, String itemId) throws Exception {
    String json = new JsonObject(Map.of("type", "take", "itemId", itemId)).encode();
    session
        .writeTextMessage(json)
        .otherwiseEmpty()
        .toCompletionStage()
        .toCompletableFuture()
        .get(10, TimeUnit.SECONDS);
  }

  private static String formatted(LogRecord record) {
    return record instanceof org.jboss.logmanager.ExtLogRecord ext
        ? ext.getFormattedMessage()
        : record.getMessage();
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(condition.getAsBoolean(), "the condition never held");
  }
}
