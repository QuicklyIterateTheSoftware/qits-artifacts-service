package eu.wohlben.qits.artifacts.bus;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.SuiteBearers;
import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The release origin end to end (qits-2990): a {@code SoftwareRelease} frame handed to the durable
 * listener, read back through {@code GET /artifacts/api/release-origins}. Every case names packages
 * of its own, so the shared store's other rows never match.
 */
@QuarkusTest
class SoftwareReleaseOriginListenerTest {

  private static final String DOOR = "/artifacts/api/release-origins";

  @Inject SoftwareReleaseOriginListener listener;

  @Test
  void aReleaseIsRecordedAndReadBackByVersion() {
    String name = "qits/origin-" + UUID.randomUUID();
    deliver(release("docker", name, "2026.1206.1", "qits-artifacts-service-rr-7", "qits-artifacts-service"));

    asAgent()
        .queryParam("packageType", "docker")
        .queryParam("packageName", name)
        .queryParam("version", "2026.1206.1")
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", hasSize(1))
        .body("origins[0].packageType", equalTo("docker"))
        .body("origins[0].packageName", equalTo(name))
        .body("origins[0].version", equalTo("2026.1206.1"))
        .body("origins[0].releaseRequestQualifiedId", equalTo("qits-artifacts-service-rr-7"))
        .body("origins[0].repositoryName", equalTo("qits-artifacts-service"))
        .body("origins[0].recordedAt", notNullValue());
  }

  @Test
  void everyVersionOfAPackageIsListedNewestFirst() throws InterruptedException {
    String name = "eu.wohlben.qits:origin-" + UUID.randomUUID();
    deliver(release("MAVEN", name, "2026.1206.1", "lib-rr-1", "lib"));
    Thread.sleep(5);
    deliver(release("maven", name, "2026.1206.2", "lib-rr-2", "lib"));

    asAgent()
        .queryParam("packageType", "maven")
        .queryParam("packageName", name)
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins.version", contains("2026.1206.2", "2026.1206.1"))
        .body("origins.releaseRequestQualifiedId", contains("lib-rr-2", "lib-rr-1"));
  }

  @Test
  void aLaterEventFillsAGapAndNeverRewritesARecordedOrigin() {
    String name = "@qits/origin-" + UUID.randomUUID();
    // An older publisher: the repository name only.
    deliver(release("npm", name, "1.0.0", null, "first-repo"));
    // The same coordinate again, now naming a request and a different repository: the request is
    // a gap and is filled, the recorded repository name stays.
    deliver(release("npm", name, "1.0.0", "first-repo-rr-3", "other-repo"));
    // A replay of the first one changes nothing.
    deliver(release("npm", name, "1.0.0", null, "first-repo"));

    asAgent()
        .queryParam("packageType", "npm")
        .queryParam("packageName", name)
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", hasSize(1))
        .body("origins[0].releaseRequestQualifiedId", equalTo("first-repo-rr-3"))
        .body("origins[0].repositoryName", equalTo("first-repo"));
  }

  @Test
  void anEventWithNothingToRecordIsNotSelectedAndStoresNothing() {
    String name = "qits/origin-" + UUID.randomUUID();
    EventFrame nameless = release("docker", name, "1", null, null);
    EventFrame versionless = release("docker", name, null, "x-rr-1", "x");
    EventFrame unreadable = frame("not json at all");

    assertFalse(listener.selects(nameless));
    assertFalse(listener.selects(versionless));
    assertFalse(listener.selects(unreadable));
    // Delivered anyway (any other route): settled, nothing thrown, nothing stored.
    listener.onFrame(nameless);
    listener.onFrame(versionless);
    listener.onFrame(unreadable);

    asAgent()
        .queryParam("packageType", "docker")
        .queryParam("packageName", name)
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins", empty());
  }

  @Test
  void aManualReleaseWithOnlyARequestIsRecorded() {
    String name = "qits/origin-" + UUID.randomUUID();
    deliver(release("docker", name, "3", "some-rr-9", null));

    asAgent()
        .queryParam("packageType", "docker")
        .queryParam("packageName", name)
        .queryParam("version", "3")
        .when()
        .get(DOOR)
        .then()
        .statusCode(200)
        .body("origins[0].releaseRequestQualifiedId", equalTo("some-rr-9"))
        .body("origins[0].repositoryName", nullValue());
  }

  @Test
  void theDoorRefusesAQueryWithoutPackageTypeOrName() {
    asAgent().queryParam("packageName", "qits/x").when().get(DOOR).then().statusCode(400);
    asAgent().queryParam("packageType", "docker").when().get(DOOR).then().statusCode(400);
  }

  @Test
  void theDoorWantsABearer() {
    given().queryParam("packageType", "docker").queryParam("packageName", "qits/x")
        .when().get(DOOR).then().statusCode(401);
  }

  private void deliver(EventFrame frame) {
    assertTrue(listener.selects(frame), "the frame should be selected: " + frame.payload());
    listener.onFrame(frame);
  }

  private static RequestSpecification asAgent() {
    return given()
        .header("Authorization", SuiteBearers.bearer("dyn-release-origin-reader", "qits:agent"));
  }

  private static EventFrame release(
      String packageType, String packageName, String version, String request, String repoName) {
    StringBuilder json = new StringBuilder("{\"repoId\":\"" + UUID.randomUUID() + "\"");
    append(json, "packageType", packageType);
    append(json, "packageName", packageName);
    append(json, "version", version);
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
        SoftwareReleaseOriginListener.SIGNATURE,
        Instant.now(),
        payload,
        null,
        null,
        "dev",
        "eu.wohlben.qits:qits-ci-service");
  }
}
