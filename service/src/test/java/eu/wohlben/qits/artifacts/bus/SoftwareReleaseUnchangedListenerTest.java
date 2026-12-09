package eu.wohlben.qits.artifacts.bus;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.SuiteBearers;
import eu.wohlben.qits.artifacts.entity.ReleaseVouch;
import eu.wohlben.qits.artifacts.persistence.ReleaseVouchRepository;
import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The release vouch end to end (qits-3598): a {@code SoftwareReleaseUnchanged} frame handed to the
 * durable listener, read back as {@code vouchedBy} through {@code GET
 * /artifacts/api/release-origins}. Every case names packages of its own, so the shared store's
 * other rows never match.
 */
@QuarkusTest
class SoftwareReleaseUnchangedListenerTest {

  private static final String DOOR = "/artifacts/api/release-origins";

  @Inject SoftwareReleaseUnchangedListener listener;
  @Inject SoftwareReleaseOriginListener origins;
  @Inject ReleaseVouchRepository vouches;

  @Test
  void theConsumerIsItsOwnAndReplaysFromTheEpoch() {
    assertEquals("artifacts-release-vouches", listener.consumerId());
    assertEquals(java.util.Set.of("SoftwareReleaseUnchanged"), listener.signatures());
    assertTrue(listener.replayFromEpoch());
  }

  @Test
  void aVouchIsRecordedAgainstTheVersionDeclaredCurrentBesideItsOrigin() {
    String name = "@qits/vouch-" + UUID.randomUUID();
    deliverOrigin(name, "2026.1206.1", "old-service-rr-3", "old-service");
    // The live repository's release 2026.1209.5 was unchanged since 2026.1206.1.
    deliver(unchanged("NPM", name, "2026.1209.5", "2026.1206.1", "new-goservice-rr-1", "new-goservice"));

    asAgent()
        .queryParam("packageType", "npm")
        .queryParam("packageName", name)
        .queryParam("version", "2026.1206.1")
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", hasSize(1))
        .body("origins[0].repositoryName", equalTo("old-service"))
        .body("origins[0].releaseRequestQualifiedId", equalTo("old-service-rr-3"))
        .body("origins[0].vouchedBy", contains("new-goservice"));

    List<ReleaseVouch> rows = QuarkusTransaction.requiringNew().call(() -> vouches.ofPackage("npm", name));
    assertEquals(1, rows.size());
    assertEquals("2026.1206.1", rows.get(0).version, "the vouch names unchangedSince");
    assertEquals("new-goservice-rr-1", rows.get(0).releaseRequestQualifiedId);
  }

  @Test
  void manyRepositoriesVouchSortedAndAReplayChangesNothing() {
    String name = "eu.wohlben.qits:vouch-" + UUID.randomUUID();
    deliverOrigin(name, "1", null, "a-service");
    deliver(unchanged("maven", name, "2", "1", null, "z-goservice"));
    deliver(unchanged("maven", name, "3", "1", null, "b-goservice"));
    // A later event of the same vouch fills the request; one after that never rewrites it.
    deliver(unchanged("maven", name, "2", "1", "z-goservice-rr-4", "z-goservice"));
    deliver(unchanged("maven", name, "2", "1", "z-goservice-rr-9", "z-goservice"));

    asAgent()
        .queryParam("packageType", "maven")
        .queryParam("packageName", name)
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", hasSize(1))
        .body("origins[0].vouchedBy", contains("b-goservice", "z-goservice"));
    List<ReleaseVouch> rows =
        QuarkusTransaction.requiringNew().call(() -> vouches.ofPackage("maven", name));
    assertEquals(2, rows.size());
    assertEquals("z-goservice-rr-4", rows.get(1).releaseRequestQualifiedId);
  }

  @Test
  void aVersionWithoutVouchesListsAnEmptyListAndAVouchWithoutAnOriginIsListedToo()
      throws InterruptedException {
    String name = "qits/vouch-" + UUID.randomUUID();
    deliverOrigin(name, "1", "a-rr-1", "a-service");
    Thread.sleep(5);
    deliver(unchanged("docker", name, "5", "0", null, "b-goservice"));

    asAgent()
        .queryParam("packageType", "docker")
        .queryParam("packageName", name)
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", hasSize(2))
        // The vouch was recorded after the origin, so its version is listed first.
        .body("origins.version", contains("0", "1"))
        .body("origins[0].repositoryName", nullValue())
        .body("origins[0].releaseRequestQualifiedId", nullValue())
        .body("origins[0].recordedAt", notNullValue())
        .body("origins[0].vouchedBy", contains("b-goservice"))
        .body("origins[1].vouchedBy", empty());
    asAgent()
        .queryParam("packageType", "docker")
        .queryParam("packageName", name)
        .queryParam("version", "0")
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", hasSize(1))
        .body("origins[0].vouchedBy", contains("b-goservice"));
  }

  @Test
  void anEventWithNothingToRecordIsNotSelectedAndStoresNothing() {
    String name = "qits/vouch-" + UUID.randomUUID();
    EventFrame repoless = unchanged("docker", name, "2", "1", "x-rr-1", null);
    EventFrame sinceless = unchanged("docker", name, "2", null, "x-rr-1", "x");
    EventFrame typeless = unchanged(null, name, "2", "1", null, "x");
    EventFrame unreadable = frame("not json at all");

    for (EventFrame frame : List.of(repoless, sinceless, typeless, unreadable)) {
      assertFalse(listener.selects(frame), frame.payload());
      // Delivered anyway (any other route): settled, nothing thrown, nothing stored.
      listener.onFrame(frame);
    }

    asAgent()
        .queryParam("packageType", "docker")
        .queryParam("packageName", name)
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", empty());
  }

  private void deliver(EventFrame frame) {
    assertTrue(listener.selects(frame), "the frame should be selected: " + frame.payload());
    listener.onFrame(frame);
  }

  private void deliverOrigin(String name, String version, String request, String repoName) {
    StringBuilder json = new StringBuilder("{\"repoId\":\"" + UUID.randomUUID() + "\"");
    String type = name.startsWith("@") ? "npm" : name.contains(":") ? "maven" : "docker";
    append(json, "packageType", type);
    append(json, "packageName", name);
    append(json, "version", version);
    append(json, "releaseRequestQualifiedId", request);
    append(json, "repoName", repoName);
    EventFrame frame =
        new EventFrame(
            UUID.randomUUID().toString(),
            SoftwareReleaseOriginListener.SIGNATURE,
            Instant.now(),
            json.append('}').toString(),
            null,
            null,
            "dev",
            "eu.wohlben.qits:qits-ci-service");
    assertTrue(origins.selects(frame));
    origins.onFrame(frame);
  }

  private static RequestSpecification asAgent() {
    return given()
        .header("Authorization", SuiteBearers.bearer("dyn-release-vouch-reader", "qits:agent"));
  }

  private static EventFrame unchanged(
      String packageType,
      String packageName,
      String version,
      String unchangedSince,
      String request,
      String repoName) {
    StringBuilder json = new StringBuilder("{\"repoId\":\"" + UUID.randomUUID() + "\"");
    append(json, "projectId", "qits");
    append(json, "runId", UUID.randomUUID().toString());
    append(json, "repository", repoName);
    append(json, "packageType", packageType);
    append(json, "packageName", packageName);
    append(json, "version", version);
    append(json, "unchangedSince", unchangedSince);
    append(json, "releaseRequestQualifiedId", request);
    append(json, "repoName", repoName);
    return frame(json.append('}').toString());
  }

  private static void append(StringBuilder json, String key, String value) {
    if (value != null) {
      json.append(",\"").append(key).append("\":\"").append(value).append('"');
    }
  }

  private static EventFrame frame(String payload) {
    return new EventFrame(
        UUID.randomUUID().toString(),
        SoftwareReleaseUnchangedListener.SIGNATURE,
        Instant.now(),
        payload,
        null,
        null,
        "dev",
        "eu.wohlben.qits:qits-ci-service");
  }
}
