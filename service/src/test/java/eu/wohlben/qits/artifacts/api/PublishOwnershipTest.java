package eu.wohlben.qits.artifacts.api;

import static eu.wohlben.qits.artifacts.api.PublishWires.assertAccepted;
import static eu.wohlben.qits.artifacts.api.PublishWires.assertStatus;
import static eu.wohlben.qits.artifacts.api.PublishWires.bearer;
import static eu.wohlben.qits.artifacts.api.PublishWires.with;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.MachineTokens;
import eu.wohlben.qits.maven.TinyArtifact;
import eu.wohlben.qits.npm.TinyPackage;
import eu.wohlben.qits.sbom.TinySbom;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import java.net.URL;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-3549: a token bound to repository A cannot publish coordinates repository B owns. The first
 * claim-bearing publish of a coordinate claims it; a token with no claim publishes as before.
 *
 * <p>On {@link MachineTokens.Enforced}, the profile {@code PublishGuardTest} already starts, so this
 * suite costs no application of its own. Every coordinate is unique per test, because the ledger is
 * not wiped between them.
 */
@QuarkusTest
@TestProfile(MachineTokens.Enforced.class)
class PublishOwnershipTest {

  private static final AtomicInteger SEQ = new AtomicInteger();

  @TestHTTPResource("/")
  URL root;

  private PublishWires wires;
  private String id;
  private String repositoryA;
  private String repositoryB;

  @BeforeEach
  void ensureRepositories() {
    wires = new PublishWires(root);
    id = PublishWires.RUN + "-own-" + SEQ.incrementAndGet();
    repositoryA = UUID.randomUUID().toString();
    repositoryB = UUID.randomUUID().toString();
    PublishWires.roots()
        .forEach(
            (repository, type) ->
                given()
                    .header("Authorization", "Bearer " + MachineTokens.forSystem())
                    .contentType(ContentType.JSON)
                    .body(Map.of("type", type))
                    .when()
                    .put("/artifacts/api/repositories/" + repository)
                    .then()
                    .statusCode(200));
  }

  // --- maven ----------------------------------------------------------------------------------

  @Test
  void anotherRepositorysMavenCoordinateIsRefusedNamingTheClaimAndTheCoordinate() {
    assertAccepted(maven("1.0.0", MachineTokens.forCiRunOf(repositoryA)));

    HttpResponse<String> refused = maven("1.0.1", MachineTokens.forCiRunOf(repositoryB));

    assertStatus(403, refused);
    assertTrue(refused.body().contains(repositoryB), refused.body());
    assertTrue(refused.body().contains("maven eu.wohlben.owner:o-" + id), refused.body());
  }

  @Test
  void theOwningRepositoryKeepsPublishingItsCoordinate() {
    assertAccepted(maven("1.0.0", MachineTokens.forCiRunOf(repositoryA)));
    assertAccepted(maven("1.0.1", MachineTokens.forCiRunOf(repositoryA)));
  }

  @Test
  void aTokenWithoutTheClaimPublishesAClaimedCoordinateAsToday() {
    assertAccepted(maven("1.0.0", MachineTokens.forCiRunOf(repositoryA)));
    assertAccepted(maven("1.0.1", MachineTokens.forCiRun()));
  }

  @Test
  void aTokenWithoutTheClaimClaimsNothing() {
    assertAccepted(maven("1.0.0", MachineTokens.forCiRun()));
    // Still unclaimed, so the first claim-bearing publish takes it — and holds it after.
    assertAccepted(maven("1.0.1", MachineTokens.forCiRunOf(repositoryB)));
    assertStatus(403, maven("1.0.2", MachineTokens.forCiRunOf(repositoryA)));
  }

  @Test
  void theWildcardClaimIsNoBinding() {
    assertAccepted(maven("1.0.0", MachineTokens.forCiRunOf(repositoryA)));
    assertAccepted(maven("1.0.1", MachineTokens.forCiRunOf("*")));
  }

  // --- npm, go, sbom --------------------------------------------------------------------------

  @Test
  void anotherRepositorysNpmPackageIsRefused() {
    assertAccepted(npm("1.0.0", MachineTokens.forCiRunOf(repositoryA)));

    HttpResponse<String> refused = npm("1.0.1", MachineTokens.forCiRunOf(repositoryB));

    assertStatus(403, refused);
    assertTrue(refused.body().contains("npm @qits/owner-" + id), refused.body());
  }

  @Test
  void anotherRepositorysGoModuleIsRefused() {
    assertAccepted(go("v0.0.1", MachineTokens.forCiRunOf(repositoryA)));

    HttpResponse<String> refused = go("v0.0.2", MachineTokens.forCiRunOf(repositoryB));

    assertStatus(403, refused);
    assertTrue(refused.body().contains("go qits.localhost/owner-" + id), refused.body());
  }

  @Test
  void anSbomNeedsTheOwnerOfThePackageItDescribes() {
    assertAccepted(maven("1.0.0", MachineTokens.forCiRunOf(repositoryA)));

    assertStatus(403, sbom("1.0.0", MachineTokens.forCiRunOf(repositoryB)));
    assertAccepted(sbom("1.0.0", MachineTokens.forCiRunOf(repositoryA)));
  }

  // --- the wires ------------------------------------------------------------------------------

  private HttpResponse<String> maven(String version, String token) {
    String artifact = "o-" + id;
    return wires.send(
        "PUT",
        "artifacts/maven/maven/eu/wohlben/owner/"
            + artifact
            + "/"
            + version
            + "/"
            + artifact
            + "-"
            + version
            + ".jar",
        TinyArtifact.jar(id + version),
        bearer(token));
  }

  private HttpResponse<String> npm(String version, String token) {
    String name = "@qits/owner-" + id;
    return wires.send(
        "PUT",
        "artifacts/npm/npm/@qits%2fowner-" + id,
        TinyPackage.of(name, version).publishDocument("latest"),
        with(bearer(token), "Content-Type", "application/json"));
  }

  private HttpResponse<String> go(String version, String token) {
    String module = "qits.localhost/owner-" + id;
    return wires.send(
        "PUT",
        "artifacts/go/go/" + module + "/@v/" + version + ".mod",
        ("module " + module + "\n\ngo 1.24\n").getBytes(StandardCharsets.UTF_8),
        bearer(token));
  }

  private HttpResponse<String> sbom(String version, String token) {
    String name = "eu.wohlben.owner:o-" + id;
    return wires.send(
        "PUT",
        "artifacts/sboms/maven/" + name + "/-/" + version,
        TinySbom.document(name, version),
        bearer(token));
  }
}
