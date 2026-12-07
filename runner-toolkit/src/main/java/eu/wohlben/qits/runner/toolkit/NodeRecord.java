package eu.wohlben.qits.runner.toolkit;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One record about the node a runner sits on — a docker container event, a kernel OOM line — that
 * a domain ships to qits-observability under a bucket of its own ({@link NodeRecords}, qits-3206),
 * not in the runner's own log.
 *
 * <p><b>WARN at most, by type.</b> qits-observability turns every ERROR record into a stored error
 * issue, and something the node did — a workload killed for memory, a container that exited — is
 * the node's news, not a fault of the runner's for a person to triage. So {@link Level} has no
 * ERROR to choose: the type answers the question a reviewer would otherwise have to ask at every
 * call site.
 *
 * @param epochNanos when it happened, in nanoseconds since the epoch — the event's own time, not
 *     when it was shipped
 * @param level {@link Level#INFO} or {@link Level#WARN}
 * @param body the record's text; null is empty, and one longer than the runner log's own limit (16
 *     KiB) keeps its head, as a log line does
 * @param attributes the record's attributes, in this order, after none of the runner log's own;
 *     null is none, a null value is empty
 */
public record NodeRecord(
    long epochNanos, Level level, String body, Map<String, String> attributes) {

  /** How loud a node record is — never ERROR, see the type's javadoc. */
  public enum Level {
    INFO,
    WARN
  }

  public NodeRecord {
    Objects.requireNonNull(level, "level");
    body = Telemetry.cut(body == null ? "" : body);
    if (attributes == null || attributes.isEmpty()) {
      attributes = Map.of();
    } else {
      Map<String, String> copy = new LinkedHashMap<>();
      attributes.forEach(
          (key, value) ->
              copy.put(Objects.requireNonNull(key, "attribute key"), value == null ? "" : value));
      attributes = Collections.unmodifiableMap(copy);
    }
  }

  /** As the encoder writes it: the OTel severity number and text, and no logger attribute. */
  OtlpLogs.Entry entry() {
    return switch (level) {
      case INFO -> new OtlpLogs.Entry(epochNanos, 9, "INFO", body, null, attributes);
      case WARN -> new OtlpLogs.Entry(epochNanos, 13, "WARN", body, null, attributes);
    };
  }
}
