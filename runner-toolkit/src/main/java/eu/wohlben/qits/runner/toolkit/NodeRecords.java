package eu.wohlben.qits.runner.toolkit;

/**
 * Where a domain ships {@link NodeRecord}s: one OTLP resource of its own, posted to the runner's
 * telemetry endpoint with the runner's bearer ({@link RunnerSession#nodeRecords}, qits-3206).
 *
 * <p>{@link #ship} never blocks, never throws and does no I/O on the caller's thread — a domain
 * reading {@code docker events} or {@code /dev/kmsg} line by line must not be slowed or broken by a
 * collector that is down. The rules underneath are the runner log's own: a bounded queue that drops
 * its oldest when full and says how many, one request in flight, a failed batch dropped, never
 * retried.
 */
public interface NodeRecords {

  /** Queue one record for shipping; null is ignored. */
  void ship(NodeRecord record);
}
