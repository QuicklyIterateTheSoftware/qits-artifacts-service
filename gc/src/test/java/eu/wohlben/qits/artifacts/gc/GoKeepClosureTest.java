package eu.wohlben.qits.artifacts.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The go.mod walk behind the Go keep closure (qits-3108), without a store. */
class GoKeepClosureTest {

  @Test
  void bothRequireFormsParseAndCommentsAndQuotesAreDropped() {
    List<String[]> requires =
        GoKeepClosure.requires(
            """
            module qits.example.org/app // the app

            go 1.22

            require qits.example.org/one v0.20260101.1
            require ( "qits.example.org/two" v0.20260201.1 )
            require (
            \tqits.example.org/three v0.20260301.1 // indirect
            \tgolang.org/x/mod v0.17.0
            )
            replace qits.example.org/one => ../one
            """);

    assertEquals(
        List.of(
            "qits.example.org/one v0.20260101.1",
            "qits.example.org/two v0.20260201.1",
            "qits.example.org/three v0.20260301.1",
            "golang.org/x/mod v0.17.0"),
        requires.stream().map(r -> r[0] + " " + r[1]).toList());
  }

  @Test
  void aRequireThatIsNotAModuleAndAVersionDoesNotParse() {
    assertThrows(IllegalArgumentException.class, () -> GoKeepClosure.requires("require a b c\n"));
    assertThrows(IllegalArgumentException.class, () -> GoKeepClosure.requires("require (\na v1\n"));
  }

  @Test
  void theWalkFollowsHostedRequirementsToAFixpointAndIgnoresTheRest() {
    Map<String, String> mods =
        Map.of(
            "a@v1.0.0", "module a\nrequire b v1.0.0\nrequire golang.org/x/mod v0.17.0\n",
            "b@v1.0.0", "module b\nrequire c v1.0.0\n",
            "c@v1.0.0", "module c\nrequire a v1.0.0\n");

    GoKeepClosure.Result result =
        GoKeepClosure.from(
            Set.of("a@v1.0.0"),
            Set.of("a@v1.0.0", "b@v1.0.0", "c@v1.0.0", "d@v1.0.0"),
            identity -> mods.get(identity).getBytes(StandardCharsets.UTF_8));

    GoKeepClosure.Closed closed = assertInstanceOf(GoKeepClosure.Closed.class, result);
    assertEquals(Set.of("b@v1.0.0", "c@v1.0.0"), closed.reached().keySet());
  }

  @Test
  void aReachedVersionWithoutAGoModMakesTheWalkIncomplete() {
    GoKeepClosure.Result result =
        GoKeepClosure.from(Set.of("a@v1.0.0"), Set.of("a@v1.0.0"), identity -> null);

    GoKeepClosure.Incomplete incomplete = assertInstanceOf(GoKeepClosure.Incomplete.class, result);
    assertEquals("a@v1.0.0", incomplete.identity());
  }
}
