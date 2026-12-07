package eu.wohlben.qits.runner.toolkit;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * {@link NodeRecords} over the shared shipping core ({@link OtlpShipper}): the runner log's rules,
 * a resource of the domain's, and words of its own — every line it writes into the runner log says
 * "node record(s)" and names the service name it ships under, so a person reading that log can tell
 * a node-record bucket that cannot ship from the log's own export.
 */
final class NodeShipper implements NodeRecords {

  private static final Logger LOG = Logger.getLogger(NodeRecords.class);

  /** Ships nothing: the runner's telemetry is off. */
  static final NodeRecords OFF = record -> {};

  private final OtlpShipper shipper;

  NodeShipper(
      Vertx vertx,
      String who,
      String serviceName,
      Http http,
      String endpoint,
      Map<String, String> resource,
      String scopeVersion,
      Telemetry.Settings settings,
      LongSupplier nowNanos) {
    this.shipper =
        new OtlpShipper(
            vertx,
            http,
            endpoint,
            resource,
            scopeVersion,
            settings,
            nowNanos,
            new NodeVoice(who, serviceName));
  }

  @Override
  public void ship(NodeRecord record) {
    if (record == null) {
      return;
    }
    try {
      shipper.offer(record.entry());
    } catch (RuntimeException never) {
      // A queue's offer and a record's own fields cannot throw; if one ever does, the caller is a
      // domain's event reader, which must not be the one to find out.
    }
  }

  void start(Supplier<Future<String>> token) {
    shipper.start(token);
  }

  Future<Void> stopAsync() {
    return shipper.stopAsync();
  }

  /** For the suite: one batch now. */
  Future<Void> send() {
    return shipper.send();
  }

  private record NodeVoice(String who, String serviceName) implements OtlpShipper.Voice {
    @Override
    public void started(String url) {
      LOG.infof("%s ships node records of %s to %s", who, serviceName, url);
    }

    @Override
    public void failing(int count, String url, String problem) {
      LOG.warnf(
          "%s could not ship %d node record(s) of %s to %s: %s; dropping them until it can",
          who, count, serviceName, url, problem);
    }

    @Override
    public void recovered(String url) {
      LOG.infof("%s ships node records of %s to %s again", who, serviceName, url);
    }

    @Override
    public OtlpLogs.Entry dropped(long count, long nowNanos) {
      return new NodeRecord(
              nowNanos,
              NodeRecord.Level.WARN,
              who + " dropped " + count + " node record(s) of " + serviceName
                  + ": the queue was full",
              Map.of())
          .entry();
    }
  }
}
