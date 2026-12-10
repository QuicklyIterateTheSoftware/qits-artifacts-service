package eu.wohlben.qits.artifacts.contracts.consumer;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import au.com.dius.pact.core.model.V4Pact;
import com.fasterxml.jackson.databind.JsonNode;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>The consumer half of the idp contract</b> (qits-1149): {@code GET /artifacts/token} on this
 * running application, with the relay pointed at a pact mock server that answers what {@link
 * ConsumerContract}'s idp row promises — and the docker token this service made of it compared
 * with what the mock answered.
 *
 * <p>A {@code @QuarkusTest}, unlike {@link ConsumerPactTest}: the relay is a Vert.x route handler,
 * so the honest way to run it is through the route. The relay reads its target from config at
 * boot, so this profile points it at a {@link PactMockRelay} held from before the application
 * starts, and each row's mock server binds a port of its own that the relay forwards to
 * (qits-3703).
 */
@QuarkusTest
@TestProfile(IdpConsumerPactTest.MockIdp.class)
class IdpConsumerPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  /** The {@link PactMockRelay} the application calls the mock idp through. */
  static final String RELAY = "qits.artifacts.test.mock-idp";

  /** The relay pointed at the mock server; nothing else changes. */
  public static class MockIdp implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of(
          "qits.artifacts.registry.idp-token-url", "http://127.0.0.1:" + port() + "/idp/token");
    }
  }

  @Test
  void theRelayAsksTheIdpAndHandsBackItsToken() {
    ConsumerContract.Provider provider = ConsumerContract.IDP;
    ProviderGoldenMasters masters =
        ProviderGoldenMasters.of(provider.application(), provider.repository());
    for (ConsumerContract.Row row : ConsumerContract.rows(provider)) {
      if (row.read() != null) {
        continue; // a plain reader's row (the key read): ConsumerPactTest runs it
      }
      if (!row.trigger().equals(ConsumerContract.REGISTRY_TOKEN)) {
        continue; // the qits client's own mint: IdpTokenMintPactTest runs it
      }
      Map<String, String> params = masters.params(row.state());
      V4Pact pact = ConsumerContract.pact(provider, List.of(row));
      // A refusal is a status and carries no body the relay reads: it must answer 401, mint nothing.
      boolean refused = masters.operation(row.state(), row.operationId()).status() >= 300;
      JsonNode recorded = refused ? null : ConsumerPactTest.answered(pact, row);
      PactVerificationResult result =
          ConsumerPactRunnerKt.runConsumerTest(
              pact,
              MockProviderConfig.Companion.httpConfig("127.0.0.1", 0, PactSpecVersion.V4),
              (mockServer, context) -> {
                PactMockRelay.target(RELAY, mockServer.getPort());
                Response answer =
                    given()
                        .header("Authorization", params.get("authorization"))
                        .when()
                        .get("/artifacts/token");
                if (refused) {
                  assertEquals(401, answer.statusCode(), answer.asString());
                  assertEquals(
                      "the identity provider refused these credentials",
                      answer.path("errors[0].message"));
                  return null;
                }
                assertEquals(200, answer.statusCode(), answer.asString());
                assertEquals(recorded.path("access_token").asText(), answer.path("token"));
                assertEquals(
                    recorded.path("expires_in").asLong(),
                    ((Number) answer.path("expires_in")).longValue());
                return null;
              });
      assertInstanceOf(PactVerificationResult.Ok.class, result, row.description() + ": " + result);
    }
  }

  /**
   * The port the application calls the mock idp on: a {@link PactMockRelay} held for the JVM's
   * life, forwarding to whichever port the running test's mock server bound (qits-3703).
   */
  static int port() {
    return PactMockRelay.port(RELAY);
  }
}
