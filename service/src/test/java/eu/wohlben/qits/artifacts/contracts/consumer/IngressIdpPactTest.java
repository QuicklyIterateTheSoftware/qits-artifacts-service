package eu.wohlben.qits.artifacts.contracts.consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import au.com.dius.pact.consumer.ConsumerPactRunnerKt;
import au.com.dius.pact.consumer.PactVerificationResult;
import au.com.dius.pact.consumer.model.MockProviderConfig;
import au.com.dius.pact.core.model.PactSpecVersion;
import com.fasterxml.jackson.databind.JsonNode;
import eu.wohlben.qits.ingress.IdpCalls;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The direct-ingress gate's idp rows of {@link ConsumerContract} (qits-3260), made by
 * qits-ingress-core's own {@link IdpCalls} against the pact mock server, so the pact holds what the
 * library really sends. qits-mirror-service's test of the same name, on this repository's contract
 * table. It shares {@link IdpTokenMintPactTest}'s profile, and so its application and its {@link
 * PactMockRelay}.
 */
@QuarkusTest
@TestProfile(IdpTokenMintPactTest.MockIdp.class)
class IngressIdpPactTest {

  static {
    System.setProperty("pact_do_not_track", "true");
  }

  @Inject IdpCalls calls;

  /** The client id and secret the introspection states name: this service's own idp client. */
  static String[] introspector() {
    String basic = params(row(ConsumerContract.GATE_TOKEN)).get("authorization");
    return new String(
            Base64.getDecoder().decode(basic.substring("Basic ".length())), StandardCharsets.UTF_8)
        .split(":", 2);
  }

  @Test
  void aBasicClientIdAndSecretIsSpentAsItCame() {
    ConsumerContract.Row row = row(ConsumerContract.GATE_GRANT);
    String authorization = params(row).get("authorization");
    String minted = answer(row).path("access_token").asText();
    verify(
        row,
        () -> {
          IdpCalls.Answer answer = await(calls.grant(authorization));
          assertEquals(200, answer.status());
          assertEquals(minted, new JsonObject(answer.body()).getString("access_token"));
        });
  }

  @Test
  void aCommissionedTokenIsIntrospectedWithTheServicesOwnClient() {
    ConsumerContract.Row row = row(ConsumerContract.GATE_TOKEN);
    String token = params(row).get("token");
    JsonNode expected = answer(row);
    verify(
        row,
        () -> {
          IdpCalls.Answer answer = await(calls.introspectToken(token));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.path("accessToken").asText(), body.getString("accessToken"));
          assertEquals(expected.path("expiresIn").asLong(), body.getLong("expiresIn"));
        });
  }

  @Test
  void aDeletedTokenIsRefused() {
    ConsumerContract.Row row = row(ConsumerContract.GATE_DELETED_TOKEN);
    String token = params(row).get("token");
    verify(row, () -> assertEquals(404, await(calls.introspectToken(token)).status()));
  }

  @Test
  void aSessionCookieIsIntrospectedWithTheServicesOwnClient() {
    ConsumerContract.Row row = row(ConsumerContract.SESSION_GATE);
    String cookie = params(row).get("sessionToken");
    JsonNode expected = answer(row);
    verify(
        row,
        () -> {
          IdpCalls.Answer answer = await(calls.introspectSession(cookie));
          assertEquals(200, answer.status());
          JsonObject body = new JsonObject(answer.body());
          assertEquals(expected.path("userId").asText(), body.getString("userId"));
          assertEquals(expected.path("expiresAt").asText(), body.getString("expiresAt"));
        });
  }

  @Test
  void anUnknownSessionIsRefused() {
    ConsumerContract.Row row = row(ConsumerContract.SESSION_GATE_UNKNOWN);
    String cookie = params(row).get("sessionToken");
    verify(row, () -> assertEquals(404, await(calls.introspectSession(cookie)).status()));
  }

  private interface Body {
    void run() throws Exception;
  }

  private static void verify(ConsumerContract.Row row, Body body) {
    PactVerificationResult result =
        ConsumerPactRunnerKt.runConsumerTest(
            ConsumerContract.pact(ConsumerContract.IDP, List.of(row)),
            MockProviderConfig.Companion.httpConfig("127.0.0.1", 0, PactSpecVersion.V4),
            (mockServer, context) -> {
              PactMockRelay.target(IdpTokenMintPactTest.RELAY, mockServer.getPort());
              body.run();
              return null;
            });
    assertInstanceOf(PactVerificationResult.Ok.class, result, row.description() + ": " + result);
  }

  private static <T> T await(io.vertx.core.Future<T> future) throws Exception {
    return future.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
  }

  private static ConsumerContract.Row row(ConsumerContract.Trigger trigger) {
    return ConsumerContract.rows(ConsumerContract.IDP).stream()
        .filter(r -> r.trigger().equals(trigger))
        .findFirst()
        .orElseThrow();
  }

  private static Map<String, String> params(ConsumerContract.Row row) {
    return IdpTokenMintPactTest.idp().params(row.state());
  }

  private static JsonNode answer(ConsumerContract.Row row) {
    return IdpTokenMintPactTest.idp().json(row.state(), row.operationId());
  }
}
