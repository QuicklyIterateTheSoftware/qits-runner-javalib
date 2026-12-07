package eu.wohlben.qits.runner.toolkit;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The shipping core under one OTLP resource: a bounded queue, a timer on the Vert.x loop, one
 * request in flight. {@link Telemetry} ships the runner's own log through one; each {@link
 * NodeRecords} a domain asks its session for ships through another, under a resource of its own
 * (qits-3206). The rules are the log's, and they hold for both because the reasons do:
 *
 * <ul>
 *   <li>{@link #offer} never blocks and does no I/O on the caller's thread. A full queue drops its
 *       <em>oldest</em> entry — the newest explain what is happening now — and the count is shipped
 *       as one WARN record at the head of the next batch.
 *   <li>A batch that fails is dropped, never retried: a collector that is down must cost the memory
 *       the queue already bounds, not a backlog that grows with the outage.
 *   <li>One log line when shipping starts failing and one when it recovers, never one per batch.
 *   <li>Entries offered before {@link #start} wait in the queue for the bearer.
 * </ul>
 *
 * <p>What it says — those two lines, its start, and the dropped-count record — is its owner's
 * ({@link Voice}), so the runner's own log keeps its words exactly and a node-record shipper's are
 * told apart from them in the runner log.
 */
final class OtlpShipper {

  /** The words a shipper's owner speaks in; each is called at most once per state change. */
  interface Voice {
    /** Shipping began, to {@code url}. */
    void started(String url);

    /** A batch of {@code count} could not be shipped, and the last one could: from now on failing. */
    void failing(int count, String url, String problem);

    /** A batch was shipped after a failing one. */
    void recovered(String url);

    /** The record that says {@code count} entries were dropped from a full queue. */
    OtlpLogs.Entry dropped(long count, long nowNanos);
  }

  private final Vertx vertx;
  private final Http http;
  private final String endpoint;
  private final Map<String, String> resource;
  private final String scopeVersion;
  private final Telemetry.Settings settings;
  private final LongSupplier nowNanos;
  private final Voice voice;

  private final ArrayBlockingQueue<OtlpLogs.Entry> queue;
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicBoolean inFlight = new AtomicBoolean();
  private final AtomicBoolean failing = new AtomicBoolean();

  private volatile Supplier<Future<String>> token;
  private volatile long timer = -1;

  /**
   * @param endpoint the OTLP endpoint, {@link Telemetry#LOGS_PATH} appended to it; null ships
   *     nothing and queues nothing
   */
  OtlpShipper(
      Vertx vertx,
      Http http,
      String endpoint,
      Map<String, String> resource,
      String scopeVersion,
      Telemetry.Settings settings,
      LongSupplier nowNanos,
      Voice voice) {
    this.vertx = vertx;
    this.http = http;
    this.endpoint = endpoint;
    this.resource = Map.copyOf(resource);
    this.scopeVersion = scopeVersion;
    this.settings = settings;
    this.nowNanos = nowNanos;
    this.voice = voice;
    this.queue = new ArrayBlockingQueue<>(Math.max(1, settings.capacity()));
  }

  boolean enabled() {
    return endpoint != null;
  }

  /** Where batches are posted, or null. */
  String url() {
    return endpoint == null ? null : endpoint + Telemetry.LOGS_PATH;
  }

  /**
   * The resource every batch carries. Insertion order is not kept ({@link Map#copyOf}), as it never
   * was for the runner's own log; the receiver reads attributes by key.
   */
  Map<String, String> resource() {
    return resource;
  }

  /** Queue one entry, dropping the oldest when full. Nothing else, on the caller's thread. */
  void offer(OtlpLogs.Entry entry) {
    if (!enabled() || entry == null) {
      return;
    }
    while (!queue.offer(entry)) {
      if (queue.poll() != null) {
        dropped.incrementAndGet();
      }
    }
  }

  /** Begin sending, with this bearer. Idempotent; a no-op when {@link #enabled()} is not. */
  synchronized void start(Supplier<Future<String>> token) {
    if (!enabled() || timer >= 0) {
      return;
    }
    this.token = token;
    timer = vertx.setPeriodic(settings.intervalMillis(), id -> send());
    voice.started(url());
  }

  /** Stop the timer and send what is queued, waiting at most {@code waitMillis} for it. */
  void stop(long waitMillis) {
    try {
      stopAsync().toCompletionStage().toCompletableFuture().get(waitMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception lastWordsLost) {
      // The process is on its way out; the container's own log still has every line.
    }
  }

  /** Stop the timer and send one last batch; completes when it is answered. Never fails. */
  Future<Void> stopAsync() {
    long t;
    synchronized (this) {
      t = timer;
      timer = -1;
    }
    if (t >= 0) {
      vertx.cancelTimer(t);
    }
    if (token == null) {
      return Future.succeededFuture();
    }
    return send();
  }

  /**
   * Send one batch now, if none is in flight and there is a bearer to send it with. Completes when
   * that batch is answered (or dropped); never fails.
   */
  Future<Void> send() {
    Supplier<Future<String>> bearer = token;
    if (bearer == null || !inFlight.compareAndSet(false, true)) {
      return Future.succeededFuture();
    }
    List<OtlpLogs.Entry> batch = new ArrayList<>();
    long lost = dropped.getAndSet(0);
    if (lost > 0) {
      batch.add(voice.dropped(lost, nowNanos.getAsLong()));
    }
    queue.drainTo(batch, settings.batch() - batch.size());
    if (batch.isEmpty()) {
      inFlight.set(false);
      return Future.succeededFuture();
    }
    byte[] body = OtlpLogs.encode(resource, Telemetry.SCOPE, scopeVersion, batch);
    return bearer
        .get()
        .compose(
            bearerToken ->
                http.post(
                    url(),
                    Map.of(
                        "Content-Type", "application/x-protobuf",
                        "Authorization", "Bearer " + bearerToken),
                    Buffer.buffer(body)))
        .transform(
            answered -> {
              inFlight.set(false);
              String problem =
                  answered.failed()
                      ? String.valueOf(answered.cause().getMessage())
                      : answered.result().status() / 100 == 2
                          ? null
                          : "the collector answered " + answered.result().status();
              report(problem, batch.size());
              if (problem == null && queue.size() >= settings.batch()) {
                vertx.runOnContext(v -> send());
              }
              return Future.succeededFuture();
            });
  }

  private void report(String problem, int count) {
    if (problem != null && failing.compareAndSet(false, true)) {
      voice.failing(count, url(), problem);
    } else if (problem == null && failing.compareAndSet(true, false)) {
      voice.recovered(url());
    }
  }
}
