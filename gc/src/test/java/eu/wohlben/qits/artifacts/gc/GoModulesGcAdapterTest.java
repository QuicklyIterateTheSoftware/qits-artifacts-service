package eu.wohlben.qits.artifacts.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.control.GoModulesProfile;
import eu.wohlben.qits.artifacts.entity.GoModuleFile;
import eu.wohlben.qits.artifacts.entity.GoModuleVersion;
import eu.wohlben.qits.artifacts.gc.dto.GcIdentity;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The own engine over hosted Go modules (qits-3108): a version is one identity, the belt keeps the
 * newest two releases per module, a go.mod pin from qits-maintenance keeps a version, and the go.mod
 * requirements of what is kept are kept with it. A closure that cannot finish keeps everything.
 */
@QuarkusTest
class GoModulesGcAdapterTest extends GcFixture {

  private static final String REPO = "go";
  private static final String LIB = "qits.example.org/lib";
  private static final String APP = "qits.example.org/app";

  @Inject GoModulesGcStrategy strategy;

  @Test
  void theNewestTwoReleasesStayAndTheOlderOneGoesWithItsContentHash() {
    repository();
    publish(LIB, "v0.20260101.1", goMod(LIB), 400);
    publish(LIB, "v0.20260201.1", goMod(LIB), 300);
    publish(LIB, "v0.20260301.1", goMod(LIB), 200);
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                contentHashes.insertIfAbsent(
                    REPO, "go", LIB, "v0.20260101.1", "v1:sha256:" + "a".repeat(64), Instant.now()));

    GcStrategy.Plan plan = strategy.plan(census.take(), GcPins.none());

    assertEquals(List.of(LIB + "@v0.20260101.1"), identities(plan.dead()));
    assertEquals(OwnArtifactsStrategy.KEPT_RELEASE, ruleFor(plan.kept(), LIB + "@v0.20260301.1"));

    deletedOnTheRunThatFindsIt(
        strategy,
        LIB + "@v0.20260101.1",
        () ->
            QuarkusTransaction.requiringNew()
                .call(() -> goFiles.count("modulePath = ?1 and version = ?2", LIB, "v0.20260101.1") > 0));
    assertEquals(
        0, goVersions.count("modulePath = ?1 and version = ?2", LIB, "v0.20260101.1"),
        "the lock row goes with the files");
    assertTrue(
        contentHashes.findOne(REPO, "go", LIB, "v0.20260101.1").isEmpty(),
        "the content hash goes with the version");
  }

  @Test
  void aVersionAGoModOnMainRequiresIsKeptUnderMaintenancesSentence() {
    repository();
    publish(LIB, "v0.20260101.1", goMod(LIB), 400);
    publish(LIB, "v0.20260201.1", goMod(LIB), 300);
    publish(LIB, "v0.20260301.1", goMod(LIB), 200);

    GcStrategy.Plan plan = strategy.plan(census.take(), goPins(LIB + "@v0.20260101.1"));

    assertEquals(List.of(), plan.dead());
    assertEquals(GcPins.BY_MANIFEST, ruleFor(plan.kept(), LIB + "@v0.20260101.1"));
  }

  @Test
  void whatAKeptVersionsGoModRequiresIsKeptWithIt() {
    // Minimal version selection reads the go.mod of every version in the graph, so an old lib
    // version a kept app version requires must stay although the belt has passed it.
    repository();
    publish(LIB, "v0.20260101.1", goMod(LIB), 400);
    publish(LIB, "v0.20260201.1", goMod(LIB), 300);
    publish(LIB, "v0.20260301.1", goMod(LIB), 200);
    publish(APP, "v0.20260401.1", goMod(APP, LIB + " v0.20260101.1"), 100);

    GcStrategy.Plan plan = strategy.plan(census.take(), GcPins.none());

    assertEquals(List.of(), plan.dead());
    assertTrue(
        ruleFor(plan.kept(), LIB + "@v0.20260101.1").contains("required by the go.mod of " + APP),
        plan.kept().toString());
  }

  @Test
  void aKeptVersionWithNoGoModKeepsEveryGoIdentity() {
    repository();
    publish(LIB, "v0.20260101.1", goMod(LIB), 400);
    publish(LIB, "v0.20260201.1", goMod(LIB), 300);
    publish(LIB, "v0.20260301.1", null, 200);

    GcStrategy.Plan plan = strategy.plan(census.take(), GcPins.none());

    assertEquals(List.of(), plan.dead(), "a partial closure is never a deletion");
    assertTrue(
        ruleFor(plan.kept(), LIB + "@v0.20260101.1").startsWith("go collects nothing this run"),
        plan.kept().toString());
  }

  @Test
  void aPreReleaseSpendsNoBeltSlot() {
    repository();
    publish(LIB, "v0.20260101.1", goMod(LIB), 400);
    publish(LIB, "v0.20260201.1", goMod(LIB), 300);
    publish(LIB, "v0.20260301.1-rc.1", goMod(LIB), 200);

    GcStrategy.Plan plan = strategy.plan(census.take(), GcPins.none());

    assertEquals(List.of(LIB + "@v0.20260301.1-rc.1"), identities(plan.dead()));
    assertEquals(GoModulesProfile.KEY, strategy.type());
  }

  // --- fixture ---------------------------------------------------------------------------------

  private void repository() {
    repositoryService.ensure(REPO, GoModulesProfile.KEY);
  }

  private static String goMod(String module, String... requires) {
    StringBuilder text = new StringBuilder("module " + module + "\n\ngo 1.22\n");
    if (requires.length > 0) {
      text.append("\nrequire (\n");
      for (String require : requires) {
        text.append("\t").append(require).append(" // indirect\n");
      }
      text.append(")\n");
    }
    return text.toString();
  }

  /**
   * One published version: its .mod (unless {@code goMod} is null), a .zip and a .info, all aged
   * past the grace window by {@code days}.
   */
  private void publish(String module, String version, String goMod, int days) {
    Instant at = Instant.now().minus(Duration.ofDays(days));
    String zip = store((module + "@" + version + " zip").getBytes(StandardCharsets.UTF_8));
    String info = store(("{\"Version\":\"" + version + "\"}").getBytes(StandardCharsets.UTF_8));
    String mod = goMod == null ? null : store(goMod.getBytes(StandardCharsets.UTF_8));
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              GoModuleVersion row = new GoModuleVersion();
              row.repository = REPO;
              row.modulePath = module;
              row.version = version;
              row.createdAt = at;
              goVersions.persist(row);
              file(module, version, GoModuleFile.ZIP, zip, at);
              file(module, version, GoModuleFile.INFO, info, at);
              if (mod != null) {
                file(module, version, GoModuleFile.MOD, mod, at);
              }
            });
    for (String blob : mod == null ? List.of(zip, info) : List.of(zip, info, mod)) {
      backdate(blob, Duration.ofDays(days));
    }
  }

  private void file(String module, String version, String kind, String blobId, Instant at) {
    GoModuleFile row = new GoModuleFile();
    row.repository = REPO;
    row.modulePath = module;
    row.version = version;
    row.kind = kind;
    row.blobId = blobId;
    row.sizeBytes = 1;
    row.createdAt = at;
    goFiles.persist(row);
  }

  private static GcPins goPins(String... identities) {
    return new GcPins(
        Map.of(),
        "",
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(),
        Set.of(identities),
        List.of(),
        List.of());
  }

  private static List<String> identities(List<GcIdentity> identities) {
    return identities.stream().map(GcIdentity::identity).toList();
  }

  private static String ruleFor(List<GcIdentity> identities, String identity) {
    return identities.stream()
        .filter(candidate -> candidate.identity().equals(identity))
        .map(GcIdentity::rule)
        .findFirst()
        .orElseThrow(() -> new AssertionError(identity + " is in neither list: " + identities));
  }
}
