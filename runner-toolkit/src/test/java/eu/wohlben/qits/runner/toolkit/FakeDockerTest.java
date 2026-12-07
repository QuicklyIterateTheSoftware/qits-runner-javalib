package eu.wohlben.qits.runner.toolkit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.LifecyclePolicy;
import eu.wohlben.qits.containers.driver.spec.VolumeSpec;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The fake docker the suites stand on, driven through the production seam — the session's
 * runner-namespaced qits-containers driver forking the script — so its argv record and its small
 * state model are what a two-runners-on-one-node suite can trust.
 */
@EnabledOnOs(OS.LINUX)
class FakeDockerTest {

  private static final Duration T = Duration.ofSeconds(10);

  @TempDir Path dir;

  private ContainersDriver driver(FakeDocker docker) throws Exception {
    RunnerSettings settings =
        RunnerSettings.parse(
            Toy.IDENTITY,
            Map.of(
                    "QITS_TOY_RUNNER_URL", "http://127.0.0.1:1",
                    "QITS_TOY_RUNNER_ID", "r1",
                    "QITS_TOY_RUNNER_DOCKER_BINARY", docker.binary())
                ::get);
    RunnerDocker runnerDocker = RunnerDocker.of(Toy.IDENTITY, settings);
    return new RunnerSession(
            Toy.IDENTITY,
            settings,
            runnerDocker,
            new RegistryLogin(Toy.IDENTITY, runnerDocker, () -> null),
            null)
        .driver();
  }

  @Test
  void theSessionsDriverRunsTheScriptAndEveryArgvIsRecorded() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    ContainersDriver driver = driver(docker);

    ContainersDriver.Started started =
        driver.run(
            ContainerSpec.builder("alpine:3").build(),
            "qits-toy-runner-item-a",
            Map.of("qits.toy.runner", "r1", "qits.toy.runner.item", "a"),
            LifecyclePolicy.explicitLifetime(),
            T);
    assertTrue(started.started(), started::toString);
    assertEquals("qits-toy-runner-item-a", started.containerId());

    List<String> run = docker.calls("run").getFirst();
    assertTrue(run.contains("qits.toy.runner=r1"), run::toString);
    assertEquals(
        Map.of("qits.toy.runner", "r1", "qits.toy.runner.item", "a"),
        docker.containers().get("qits-toy-runner-item-a"));

    assertFalse(
        driver.run(
                ContainerSpec.builder("alpine:3").build(),
                "qits-toy-runner-item-a",
                Map.of("qits.toy.runner", "r1"),
                LifecyclePolicy.explicitLifetime(),
                T)
            .started(),
        "a taken name is docker's own conflict");
  }

  @Test
  void listingAndRemovalAreByExactLabelAndExactName() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker
        .container("mine", Map.of("qits.toy.runner", "r1"))
        .container("theirs", Map.of("qits.toy.runner", "r2"))
        .container("ci", Map.of("qits.ci.runner", "r1"));
    ContainersDriver driver = driver(docker);

    assertEquals(List.of("mine"), driver.listByLabels(Map.of("qits.toy.runner", "r1"), T));
    assertTrue(driver.remove("mine", T).ok());
    assertEquals(List.of("ci", "theirs"), List.copyOf(docker.containers().keySet()));
    assertFalse(driver.remove("mine", T).ok(), "gone is docker's no-such-container");
  }

  @Test
  void aKeyOnlyLabelFilterMatchesEveryValueAndANameFilterMatchesNothing() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker
        .container("mine", Map.of("qits.toy.runner", "r1"))
        .container("theirs", Map.of("qits.toy.runner", "r2"));
    assertEquals(
        List.of("mine", "theirs"), ps(docker, "ps", "-aq", "--filter", "label=qits.toy.runner"));
    // A name= filter is a substring match on real docker: the fake matches nothing, so a caller
    // that relied on one finds out here rather than on a shared node.
    assertEquals(List.of(), ps(docker, "ps", "-aq", "--filter", "name=mine"));
  }

  private static List<String> ps(FakeDocker docker, String... argv) throws Exception {
    List<String> command = new java.util.ArrayList<>(List.of(docker.binary()));
    command.addAll(List.of(argv));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String out = new String(process.getInputStream().readAllBytes());
    assertEquals(0, process.waitFor());
    return out.lines().filter(l -> !l.isBlank()).toList();
  }

  @Test
  void volumesAreCreatedListedByLabelAndRemoved() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    ContainersDriver driver = driver(docker);

    assertTrue(
        driver
            .ensureVolume(
                new VolumeSpec("qits-toy-runner-state-r1"), Map.of("qits.toy.runner", "r1"), T)
            .ok());
    docker.volume("qits-ci-runner-state-r1", Map.of("qits.ci.runner", "r1"));
    assertEquals(
        List.of("qits-toy-runner-state-r1"),
        driver.listVolumesByLabels(Map.of("qits.toy.runner", "r1"), T));
    assertTrue(driver.removeVolume("qits-toy-runner-state-r1", T).ok());
    assertEquals(List.of("qits-ci-runner-state-r1"), List.copyOf(docker.volumes().keySet()));
    assertTrue(
        docker.calls().contains(List.of("volume", "rm", "qits-toy-runner-state-r1")),
        docker.calls()::toString);
  }

  @Test
  void aScriptedAnswerWinsOverTheStateAndTheMoreSpecificOneWinsOverTheGeneral() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.container("c1", Map.of("qits.toy.runner", "r1"));
    docker.answer("ps", 0, "scripted\n", "");
    docker.answerFor("ps", "label=qits.toy.runner=r9", 0, "specific\n", "");
    ContainersDriver driver = driver(docker);

    assertEquals(List.of("scripted"), driver.listByLabels(Map.of("qits.toy.runner", "r1"), T));
    assertEquals(List.of("specific"), driver.listByLabels(Map.of("qits.toy.runner", "r9"), T));
  }

  /**
   * qits-3206: an attached {@code run --rm} is scripted apart from a detached {@code run -d} of the
   * same image, falls back to the {@code run} answers when it has none of its own, and never leaves
   * a container in the model.
   */
  @Test
  void aRunRmIsScriptedApartFromARunDAndLeavesNoContainer() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    RunnerDocker runner = new RunnerDocker(Toy.IDENTITY, docker.binary(), T);
    String b = docker.binary();

    RunnerDocker.Result probe = runner.run(List.of(b, "run", "--rm", "--network", "none", "img:1"));
    assertEquals(0, probe.exitCode(), "the model answers an attached run with 0");
    assertEquals(Map.of(), docker.containers(), "and leaves nothing behind");

    docker.answerFor("run", "img:1", 0, "c-from-run\n", "");
    assertEquals(
        "c-from-run",
        runner.run(List.of(b, "run", "--rm", "img:1")).stdout().strip(),
        "with no answer of its own it answers as any run of that image does");

    docker.answerFor("run-rm", "img:1", 125, "", "no /dev/kmsg here");
    RunnerDocker.Result refused = runner.run(List.of(b, "run", "--rm", "img:1"));
    assertEquals(125, refused.exitCode());
    assertEquals("no /dev/kmsg here", refused.detail());
    assertEquals(
        "c-from-run",
        runner.run(List.of(b, "run", "-d", "--name", "c", "img:1")).stdout().strip(),
        "the detached run keeps its own answer");
  }

  /**
   * An open stream, such as {@code docker events}: the scripted lines arrive at once, and the call
   * stays open for the hold, then ends with its code.
   */
  @Test
  void aHeldAnswerPrintsItsLinesAndStaysOpen() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.answer("events", 0, "{\"status\":\"oom\"}\n{\"status\":\"die\"}\n", "")
        .holdOpen("events", 30);
    Process events =
        new ProcessBuilder(docker.binary(), "events", "--format", "{{json .}}").start();
    try (java.io.BufferedReader out =
        new java.io.BufferedReader(
            new java.io.InputStreamReader(
                events.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
      assertEquals("{\"status\":\"oom\"}", out.readLine());
      assertEquals("{\"status\":\"die\"}", out.readLine());
      assertFalse(
          events.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS),
          "the stream stays open after its lines");
    } finally {
      events.descendants().forEach(ProcessHandle::destroyForcibly);
      events.destroyForcibly().waitFor();
    }

    FakeDocker ending = new FakeDocker(dir.resolve("ending"));
    ending.answer("events", 0, "{\"status\":\"start\"}\n", "");
    RunnerDocker.Result ended =
        new RunnerDocker(Toy.IDENTITY, ending.binary(), T)
            .run(List.of(ending.binary(), "events"));
    assertEquals("{\"status\":\"start\"}", ended.stdout().strip(), "without a hold it ends");
  }
}
