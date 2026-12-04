package eu.wohlben.qits.artifacts.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
            require "qits.example.org/two" v0.20260201.1
            require (
            \tqits.example.org/three v0.20260301.1 // indirect
            \tgolang.org/x/mod v0.17.0
            )
            replace qits.example.org/one => ../one
            exclude (
            \tqits.example.org/one v0.20250101.1
            )
            """);

    assertEquals(
        List.of(
            "qits.example.org/one v0.20260101.1",
            "qits.example.org/two v0.20260201.1",
            "qits.example.org/three v0.20260301.1",
            "golang.org/x/mod v0.17.0"),
        names(requires));
  }

  @Test
  void aBackquotedRequireIsRead() {
    // The review finding: a raw string used to drop out of the closure, so GC could delete a
    // version that was still required.
    assertEquals(
        List.of("qits.example.org/raw v0.20260101.1"),
        names(GoKeepClosure.requires("require (\n\t`qits.example.org/raw` `v0.20260101.1`\n)\n")));
    assertEquals(
        List.of("qits.example.org/raw v0.20260101.1"),
        names(GoKeepClosure.requires("require `qits.example.org/raw` v0.20260101.1\n")));
  }

  @Test
  void aQuotedRequireIsDecodedWithGosEscapes() {
    // \x2f is '/', \x71 is 'q': the decoded path is what the go command requires.
    assertEquals(
        List.of("qits.example.org/esc v0.20260101.1"),
        names(
            GoKeepClosure.requires(
                "require \"\\x71its.example.org\\x2fesc\" \"v0.20260101.1\" // indirect\n")));
    // A // inside a string is no comment: the path is decoded whole, then refused as invalid.
    assertThrows(
        IllegalArgumentException.class,
        () -> GoKeepClosure.requires("require \"qits.example.org/a//b\" v1.0.0\n"),
        "refused as an invalid module path rather than cut at the //");
  }

  @Test
  void anythingNotFullyUnderstoodIsRefused() {
    for (String goMod :
        List.of(
            "require a b c\n",
            "require (\nqits.example.org/x v1.0.0\n",
            "require qits.example.org/x v1.0\n",
            "require qits.example.org/x v01.0.0\n",
            "require qits.example.org/x@v1 v1.0.0\n",
            "require \"qits.example.org/x v1.0.0\n",
            "require `qits.example.org/x v1.0.0\n",
            "require \"qits.example.org/\\q\" v1.0.0\n",
            "require ( qits.example.org/x v1.0.0 )\n",
            "require (\n\tqits.example.org/x v1.0.0\n\tretract v1.0.0 v1.0.1 v1.0.2\n)\n",
            "require (\n\tfrobnicate qits.example.org/x v1.0.0\n)\n",
            "requires qits.example.org/x v1.0.0\n",
            "frobnicate\n")) {
      assertThrows(IllegalArgumentException.class, () -> GoKeepClosure.requires(goMod), goMod);
    }
  }

  @Test
  void aGoModTheParserRefusesMakesTheWalkIncomplete() {
    GoKeepClosure.Result result =
        GoKeepClosure.from(
            Set.of("a@v1.0.0"),
            Set.of("a@v1.0.0"),
            identity -> "module a\nrequire `b` garbage\n".getBytes(StandardCharsets.UTF_8));

    GoKeepClosure.Incomplete incomplete = assertInstanceOf(GoKeepClosure.Incomplete.class, result);
    assertTrue(incomplete.reason().contains("does not parse"), incomplete.reason());
  }

  private static List<String> names(List<String[]> requires) {
    return requires.stream().map(r -> r[0] + " " + r[1]).toList();
  }

  @Test
  void theWalkFollowsHostedRequirementsToAFixpointAndIgnoresTheRest() {
    Map<String, String> mods =
        Map.of(
            "x.org/a@v1.0.0", "module x.org/a\nrequire x.org/b v1.0.0\nrequire golang.org/x/mod v0.17.0\n",
            "x.org/b@v1.0.0", "module x.org/b\nrequire x.org/c v1.0.0\n",
            "x.org/c@v1.0.0", "module x.org/c\nrequire x.org/a v1.0.0\n");

    GoKeepClosure.Result result =
        GoKeepClosure.from(
            Set.of("x.org/a@v1.0.0"),
            Set.of("x.org/a@v1.0.0", "x.org/b@v1.0.0", "x.org/c@v1.0.0", "x.org/d@v1.0.0"),
            identity -> mods.get(identity).getBytes(StandardCharsets.UTF_8));

    GoKeepClosure.Closed closed = assertInstanceOf(GoKeepClosure.Closed.class, result);
    assertEquals(Set.of("x.org/b@v1.0.0", "x.org/c@v1.0.0"), closed.reached().keySet());
  }

  @Test
  void aReachedVersionWithoutAGoModMakesTheWalkIncomplete() {
    GoKeepClosure.Result result =
        GoKeepClosure.from(Set.of("a@v1.0.0"), Set.of("a@v1.0.0"), identity -> null);

    GoKeepClosure.Incomplete incomplete = assertInstanceOf(GoKeepClosure.Incomplete.class, result);
    assertEquals("a@v1.0.0", incomplete.identity());
  }
}
