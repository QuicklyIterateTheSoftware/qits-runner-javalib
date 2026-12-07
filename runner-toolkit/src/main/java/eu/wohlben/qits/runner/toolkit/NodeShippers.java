package eu.wohlben.qits.runner.toolkit;

import io.vertx.core.Future;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The runtime's node-record shippers, one per service name ({@link RunnerSession#nodeRecords}):
 * built on the runner's {@link Telemetry} — its endpoint, client, settings and clock — started with
 * the bearer the log is started with, and flushed when the runner stops.
 *
 * <p>A shipper asked for before the runner has a bearer is started when it gets one, and queues
 * until then, exactly like the runner's own log lines; one asked for afterwards starts at once.
 */
final class NodeShippers {

  /** A service name a bucket can be: qits-observability's {@code _service/<name>}. */
  static final Pattern SERVICE_NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,99}");

  /** The resource keys the toolkit writes; a caller's resource may not override one. */
  static final Set<String> OWN_KEYS =
      Set.of("service.name", "service.version", "host.arch", "os.type");

  private record Shipper(Map<String, String> resource, NodeRecords records) {}

  private final RunnerIdentity identity;
  private final Telemetry telemetry;
  private final HostFacts host;

  // Guarded by `this`.
  private final Map<String, Shipper> shippers = new HashMap<>();
  private Supplier<Future<String>> token;
  private boolean stopped;

  NodeShippers(RunnerIdentity identity, Telemetry telemetry, HostFacts host) {
    this.identity = identity;
    this.telemetry = telemetry;
    this.host = host;
  }

  /** See {@link RunnerSession#nodeRecords}. */
  NodeRecords get(String serviceName, Map<String, String> resource) {
    if (serviceName == null || !SERVICE_NAME.matcher(serviceName).matches()) {
      throw new IllegalArgumentException(
          "a node-record service name must match "
              + SERVICE_NAME.pattern()
              + ", not '"
              + serviceName
              + "'");
    }
    if (serviceName.equals(identity.serviceName())) {
      throw new IllegalArgumentException(
          "node records cannot be shipped under "
              + serviceName
              + ": that is the runner's own log bucket");
    }
    Map<String, String> theirs = new LinkedHashMap<>();
    if (resource != null) {
      for (Map.Entry<String, String> entry : resource.entrySet()) {
        String key = entry.getKey();
        if (key == null || key.isEmpty() || entry.getValue() == null) {
          throw new IllegalArgumentException(
              "a node-record resource entry needs a key and a value: " + key);
        }
        if (OWN_KEYS.contains(key)) {
          throw new IllegalArgumentException(
              "a node-record resource cannot set " + key + "; the toolkit writes it");
        }
        theirs.put(key, entry.getValue());
      }
    }
    synchronized (this) {
      Shipper known = shippers.get(serviceName);
      if (known != null) {
        if (!known.resource().equals(theirs)) {
          throw new IllegalArgumentException(
              "node records of "
                  + serviceName
                  + " are already shipped under the resource "
                  + known.resource()
                  + ", not "
                  + theirs);
        }
        return known.records();
      }
      if (stopped) {
        return NodeShipper.OFF;
      }
      Map<String, String> whole = new LinkedHashMap<>();
      whole.put("service.name", serviceName);
      whole.put("service.version", identity.version());
      whole.put("host.arch", host.arch());
      whole.put("os.type", host.os());
      whole.putAll(theirs);
      NodeRecords records = telemetry.nodeShipper(serviceName, whole);
      shippers.put(serviceName, new Shipper(Map.copyOf(theirs), records));
      if (token != null && records instanceof NodeShipper shipper) {
        shipper.start(token);
      }
      return records;
    }
  }

  /** The runner has its bearer: every shipper so far starts, and every later one at once. */
  synchronized void start(Supplier<Future<String>> token) {
    if (stopped || this.token != null) {
      return;
    }
    this.token = token;
    for (Shipper shipper : shippers.values()) {
      if (shipper.records() instanceof NodeShipper started) {
        started.start(token);
      }
    }
  }

  /**
   * Stop every shipper and send what each has queued, all at once, waiting at most {@code
   * waitMillis} in all. A shipper asked for afterwards ships nothing.
   */
  void stop(long waitMillis) {
    List<Future<Void>> last = new ArrayList<>();
    synchronized (this) {
      stopped = true;
      for (Shipper shipper : shippers.values()) {
        if (shipper.records() instanceof NodeShipper started) {
          last.add(started.stopAsync());
        }
      }
    }
    if (last.isEmpty()) {
      return;
    }
    try {
      Future.join(last)
          .toCompletionStage()
          .toCompletableFuture()
          .get(waitMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception lastWordsLost) {
      // As for the log: the process is on its way out.
    }
  }
}
