package eu.wohlben.qits.runner.toolkit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The encoder on its own: record attributes read back by the schema's field numbers ({@link
 * OtlpDecode}), and a log line without them pinned to the bytes it was encoded as before record
 * attributes existed (qits-3206).
 */
class OtlpLogsTest {

  private static final long NOW = 1_790_000_000_000_000_000L;

  private static Map<String, String> resource() {
    Map<String, String> resource = new LinkedHashMap<>();
    resource.put("service.name", "qits-toy-runner");
    resource.put("host.arch", "amd64");
    return resource;
  }

  /** What the encoder wrote for these two lines before qits-3206, byte for byte. */
  private static final String BEFORE_ATTRIBUTES =
      "0acb010a390a210a0c736572766963652e6e616d6512110a0f716974732d746f792d72756e6e65720a140a09686f"
          + "73742e6172636812070a05616d643634128d010a270a1e65752e776f686c62656e2e716974732e72756e6e"
          + "65722e746f6f6c6b69741205312e322e331241090000f323845bd71810091a04494e464f2a0c0a0a726567"
          + "6973746572656432170a0e636f64652e6e616d65737061636512050a03612e42590000f323845bd718121f"
          + "090100f323845bd718100d1a045741524e2a030a0178590100f323845bd718";

  @Test
  void aLogLineWithoutAttributesEncodesExactlyAsBefore() {
    byte[] fiveArgs =
        OtlpLogs.encode(
            resource(),
            Telemetry.SCOPE,
            "1.2.3",
            List.of(
                new OtlpLogs.Entry(NOW, 9, "INFO", "registered", "a.B"),
                new OtlpLogs.Entry(NOW + 1, 13, "WARN", "x", null)));
    byte[] emptyAttributes =
        OtlpLogs.encode(
            resource(),
            Telemetry.SCOPE,
            "1.2.3",
            List.of(
                new OtlpLogs.Entry(NOW, 9, "INFO", "registered", "a.B", Map.of()),
                new OtlpLogs.Entry(NOW + 1, 13, "WARN", "x", null, null)));

    assertEquals(BEFORE_ATTRIBUTES, HexFormat.of().formatHex(fiveArgs));
    assertArrayEquals(fiveArgs, emptyAttributes);
  }

  @Test
  void recordAttributesFollowTheLoggerInTheirOwnOrderAndRoundTrip() {
    Map<String, String> attributes = new LinkedHashMap<>();
    attributes.put("docker.event.action", "oom");
    attributes.put("container.name", "qits-system-runner-lease-1a2b3c4d");
    attributes.put("a.first.key.sorted.last", "");

    OtlpDecode.Request request =
        OtlpDecode.decode(
            OtlpLogs.encode(
                resource(),
                Telemetry.SCOPE,
                "1.2.3",
                List.of(
                    new OtlpLogs.Entry(NOW, 13, "WARN", "oom", "a.B", attributes),
                    new OtlpLogs.Entry(NOW, 9, "INFO", "start", null, attributes))));

    Map<String, String> withLogger = new LinkedHashMap<>();
    withLogger.put(OtlpLogs.LOGGER_ATTRIBUTE, "a.B");
    withLogger.putAll(attributes);
    assertEquals(
        List.copyOf(withLogger.entrySet()),
        List.copyOf(request.lines().getFirst().attributes().entrySet()),
        "the logger first, then the record's own, in order");
    assertEquals(
        List.copyOf(attributes.entrySet()),
        List.copyOf(request.lines().get(1).attributes().entrySet()),
        "no logger, only the record's own");
    assertEquals("oom", request.lines().getFirst().body());
    assertEquals(resource(), request.resource());
  }
}
