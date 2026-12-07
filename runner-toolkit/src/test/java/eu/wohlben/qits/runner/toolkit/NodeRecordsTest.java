package eu.wohlben.qits.runner.toolkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.testing.FakeRunnerHost;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Node records (qits-3206) against a real HTTP collector ({@link FakeRunnerHost}'s receiver route),
 * decoded by the schema's field numbers ({@link OtlpDecode}): the resource of their own bucket,
 * their attributes, the runner log's queue rules, and the session door's refusals.
 */
class NodeRecordsTest {

  private static final long NOW = 1_790_000_000_000_000_000L;
  private static final HostFacts HOST = new HostFacts(true, "amd64", "linux");
  private static final String TARGET = "qits-target-7c1d2f0e";

  private final Vertx vertx = Vertx.vertx();
  private FakeRunnerHost collector;
  private Http http;
  private final List<String> logged = Collections.synchronizedList(new ArrayList<>());
  private final Handler capture =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          logged.add(
              record instanceof ExtLogRecord ext ? ext.getFormattedMessage() : record.getMessage());
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  @BeforeEach
  void setUp() throws Exception {
    collector = new FakeRunnerHost(vertx, Toy.IDENTITY, Toy.codec());
    http = new Http(vertx, 5_000);
    Logger.getLogger(NodeRecords.class.getName()).addHandler(capture);
  }

  @AfterEach
  void tearDown() throws Exception {
    Logger.getLogger(NodeRecords.class.getName()).removeHandler(capture);
    collector.close();
    vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  private Telemetry telemetry(Telemetry.Settings settings) {
    return new Telemetry(
        vertx,
        Toy.IDENTITY.logName(),
        http,
        collector.base() + FakeRunnerHost.OTEL_PATH,
        Map.of("service.name", Toy.IDENTITY.serviceName()),
        "1.2.3",
        settings,
        () -> NOW);
  }

  private NodeShippers shippers(Telemetry.Settings settings) {
    return new NodeShippers(Toy.IDENTITY, telemetry(settings), HOST);
  }

  private static Map<String, String> targetResource() {
    Map<String, String> resource = new LinkedHashMap<>();
    resource.put("qits.target.id", "7c1d2f0e-0000-4000-8000-000000000001");
    resource.put("qits.target.name", "workstation");
    return resource;
  }

  private static void await(Future<?> future) throws Exception {
    future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  private static List<String> bodies(byte[] request) {
    return OtlpDecode.decode(request).lines().stream().map(OtlpDecode.Line::body).toList();
  }

  @Test
  void recordsArePostedUnderTheirOwnResourceWithTheirAttributesAndTheRunnersBearer()
      throws Exception {
    NodeShippers shippers = shippers(new Telemetry.Settings(100, 50, 60_000));
    NodeRecords records = shippers.get(TARGET, targetResource());
    Map<String, String> attributes = new LinkedHashMap<>();
    attributes.put("docker.event.type", "container");
    attributes.put("docker.event.action", "oom");
    attributes.put("container.name", "qits-system-runner-lease-1a2b3c4d");
    records.ship(new NodeRecord(NOW - 5, NodeRecord.Level.WARN, "oom-kill", attributes));
    records.ship(new NodeRecord(NOW - 4, NodeRecord.Level.INFO, "start", null));
    shippers.start(() -> Future.succeededFuture("runner-access-token"));
    await(((NodeShipper) records).send());

    assertEquals(List.of("Bearer runner-access-token"), collector.telemetryAuthorizations);
    OtlpDecode.Request request = OtlpDecode.decode(collector.telemetryBodies.getFirst());
    Map<String, String> resource = new HashMap<>(targetResource());
    resource.put("service.name", TARGET);
    resource.put("service.version", Toy.VERSION);
    resource.put("host.arch", "amd64");
    resource.put("os.type", "linux");
    assertEquals(resource, request.resource(), "the target's bucket, never the runner's own");
    assertEquals(Telemetry.SCOPE, request.scopeName());

    OtlpDecode.Line oom = request.lines().getFirst();
    assertEquals("oom-kill", oom.body());
    assertEquals("WARN", oom.severityText());
    assertEquals(13, oom.severityNumber());
    assertEquals(NOW - 5, oom.timeUnixNano(), "the record's own time");
    assertEquals(
        List.copyOf(attributes.entrySet()),
        List.copyOf(oom.attributes().entrySet()),
        "the record's attributes, in order, and no logger");
    OtlpDecode.Line start = request.lines().get(1);
    assertEquals("INFO", start.severityText());
    assertEquals(9, start.severityNumber());
    assertEquals(Map.of(), start.attributes());
    String url = collector.base() + FakeRunnerHost.OTEL_PATH + Telemetry.LOGS_PATH;
    assertEquals(List.of("toy-runner ships node records of " + TARGET + " to " + url), logged);
  }

  @Test
  void recordsShippedBeforeTheBearerWaitForItAndALaterShipperStartsAtOnce() throws Exception {
    NodeShippers shippers = shippers(new Telemetry.Settings(100, 50, 60_000));
    NodeRecords early = shippers.get(TARGET, Map.of());
    early.ship(new NodeRecord(NOW, NodeRecord.Level.INFO, "before the bearer", Map.of()));
    await(((NodeShipper) early).send());
    assertEquals(List.of(), collector.telemetryBodies, "nothing is sent without a bearer");

    shippers.start(() -> Future.succeededFuture("t"));
    await(((NodeShipper) early).send());
    assertEquals(List.of("before the bearer"), bodies(collector.telemetryBodies.getFirst()));

    NodeRecords late = shippers.get("qits-target-other", Map.of());
    late.ship(new NodeRecord(NOW, NodeRecord.Level.INFO, "after the bearer", Map.of()));
    await(((NodeShipper) late).send());
    assertEquals(List.of("after the bearer"), bodies(collector.telemetryBodies.getLast()));
  }

  @Test
  void aFullQueueDropsItsOldestRecordsAndSaysHowManyInOneWarnRecord() throws Exception {
    NodeShippers shippers = shippers(new Telemetry.Settings(3, 50, 60_000));
    NodeRecords records = shippers.get(TARGET, Map.of());
    for (int i = 0; i < 5; i++) {
      records.ship(new NodeRecord(NOW, NodeRecord.Level.INFO, "record " + i, Map.of()));
    }
    shippers.start(() -> Future.succeededFuture("t"));
    await(((NodeShipper) records).send());

    OtlpDecode.Request request = OtlpDecode.decode(collector.telemetryBodies.getFirst());
    assertEquals(
        List.of(
            "toy-runner dropped 2 node record(s) of " + TARGET + ": the queue was full",
            "record 2",
            "record 3",
            "record 4"),
        request.lines().stream().map(OtlpDecode.Line::body).toList(),
        "the newest records survive; the loss is itself a record");
    assertEquals("WARN", request.lines().getFirst().severityText());
    assertEquals(TARGET, request.resource().get("service.name"));
  }

  @Test
  void aBatchThatCannotBeShippedIsDroppedAndSaidOnceAsNodeRecordsOfItsServiceName()
      throws Exception {
    collector.telemetryStatus = 503;
    NodeShippers shippers = shippers(new Telemetry.Settings(100, 50, 60_000));
    NodeRecords records = shippers.get(TARGET, Map.of());
    shippers.start(() -> Future.succeededFuture("t"));
    records.ship(new NodeRecord(NOW, NodeRecord.Level.INFO, "refused", Map.of()));
    await(((NodeShipper) records).send());
    records.ship(new NodeRecord(NOW, NodeRecord.Level.INFO, "refused too", Map.of()));
    await(((NodeShipper) records).send());
    collector.telemetryStatus = 200;
    records.ship(new NodeRecord(NOW, NodeRecord.Level.INFO, "after", Map.of()));
    await(((NodeShipper) records).send());

    assertEquals(List.of("after"), bodies(collector.telemetryBodies.getLast()), "never retried");
    String url = collector.base() + FakeRunnerHost.OTEL_PATH + Telemetry.LOGS_PATH;
    assertEquals(
        List.of(
            "toy-runner ships node records of " + TARGET + " to " + url,
            "toy-runner could not ship 1 node record(s) of "
                + TARGET
                + " to "
                + url
                + ": the collector answered 503; dropping them until it can",
            "toy-runner ships node records of " + TARGET + " to " + url + " again"),
        logged);
  }

  @Test
  void theSameServiceNameAnswersTheSameShipper() {
    NodeShippers shippers = shippers(new Telemetry.Settings(100, 50, 60_000));
    NodeRecords first = shippers.get(TARGET, targetResource());
    assertSame(first, shippers.get(TARGET, targetResource()));
    assertNotSame(first, shippers.get("qits-target-other", targetResource()));
    IllegalArgumentException moved =
        assertThrows(IllegalArgumentException.class, () -> shippers.get(TARGET, Map.of()));
    assertTrue(moved.getMessage().contains("already shipped under"), moved.getMessage());
  }

  @Test
  void aServiceNameOutsideItsShapeTheRunnersOwnOrAResourceSettingTheToolkitsKeysIsRefused() {
    NodeShippers shippers = shippers(new Telemetry.Settings(100, 50, 60_000));
    List<String> bad = new ArrayList<>();
    bad.add(null);
    bad.addAll(
        List.of("", "-qits", "Qits-target", "qits_target", "qits.target", "a".repeat(101), "x y"));
    for (String name : bad) {
      assertThrows(IllegalArgumentException.class, () -> shippers.get(name, Map.of()), name);
    }
    assertTrue(
        assertThrows(
                IllegalArgumentException.class,
                () -> shippers.get(Toy.IDENTITY.serviceName(), Map.of()))
            .getMessage()
            .contains("the runner's own log bucket"));
    for (String key : List.of("service.name", "service.version", "host.arch", "os.type")) {
      assertThrows(
          IllegalArgumentException.class, () -> shippers.get(TARGET, Map.of(key, "x")), key);
    }
    Map<String, String> nullValue = new HashMap<>();
    nullValue.put("qits.target.id", null);
    assertThrows(IllegalArgumentException.class, () -> shippers.get(TARGET, nullValue));
    // The edges of the shape are fine.
    shippers.get("0", Map.of());
    shippers.get("q" + "-".repeat(99), Map.of());
  }

  @Test
  void withTelemetryOffTheShipperDropsEverythingButTheRefusalsStillHold() throws Exception {
    NodeShippers shippers = new NodeShippers(Toy.IDENTITY, Telemetry.off(), HOST);
    NodeRecords records = shippers.get(TARGET, targetResource());
    assertSame(NodeShipper.OFF, records);
    records.ship(new NodeRecord(NOW, NodeRecord.Level.WARN, "nowhere", Map.of()));
    records.ship(null);
    shippers.start(() -> Future.succeededFuture("t"));
    shippers.stop(100);
    assertEquals(List.of(), collector.telemetryBodies);
    assertThrows(
        IllegalArgumentException.class, () -> shippers.get(Toy.IDENTITY.serviceName(), Map.of()));
  }

  @Test
  void stopShipsWhatIsQueuedAndALaterShipperShipsNothing() throws Exception {
    NodeShippers shippers = shippers(new Telemetry.Settings(100, 50, 3_600_000));
    NodeRecords records = shippers.get(TARGET, Map.of());
    shippers.start(() -> Future.succeededFuture("t"));
    records.ship(new NodeRecord(NOW, NodeRecord.Level.INFO, "last words", Map.of()));
    shippers.stop(5_000);
    assertEquals(List.of("last words"), bodies(collector.telemetryBodies.getFirst()));
    assertSame(NodeShipper.OFF, shippers.get("qits-target-after", Map.of()));
  }

  @Test
  void aRecordIsWarnAtMostItsBodyIsCutLikeALineAndANullAttributeIsEmpty() {
    assertEquals(
        List.of("INFO", "WARN"),
        List.of(NodeRecord.Level.values()).stream().map(Enum::name).toList(),
        "no ERROR: qits-observability would file one as an error issue");
    NodeRecord long_ =
        new NodeRecord(NOW, NodeRecord.Level.INFO, "x".repeat(Telemetry.MAX_BODY + 10), null);
    assertEquals(Telemetry.MAX_BODY + 1, long_.body().length());
    assertTrue(long_.body().endsWith("…"));
    Map<String, String> attributes = new LinkedHashMap<>();
    attributes.put("b", null);
    attributes.put("a", "1");
    NodeRecord record = new NodeRecord(NOW, NodeRecord.Level.WARN, null, attributes);
    assertEquals("", record.body());
    assertEquals(
        List.of(Map.entry("b", ""), Map.entry("a", "1")),
        List.copyOf(record.attributes().entrySet()));
    assertThrows(NullPointerException.class, () -> new NodeRecord(NOW, null, "x", null));
  }
}
