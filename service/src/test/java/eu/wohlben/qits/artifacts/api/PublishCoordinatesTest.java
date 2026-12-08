package eu.wohlben.qits.artifacts.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.api.PublishCoordinates.Coordinate;
import org.junit.jupiter.api.Test;

/** The coordinate each publish path writes (qits-3549), spelled as a release names it. */
class PublishCoordinatesTest {

  @Test
  void mavenFilesNameGroupAndArtifact() {
    Coordinate expected = new Coordinate("maven", "eu.wohlben.qits:qits-eventstream");
    String dir = "/artifacts/maven/maven/eu/wohlben/qits/qits-eventstream/2026.1.1/";
    assertEquals(expected, PublishCoordinates.of(dir + "qits-eventstream-2026.1.1.jar"));
    assertEquals(expected, PublishCoordinates.of(dir + "qits-eventstream-2026.1.1.pom.sha1"));
    assertEquals(expected, PublishCoordinates.of(dir + "qits-eventstream-2026.1.1-sources.jar"));
  }

  @Test
  void mavenMetadataNamesNothingBecauseTheStoreDiscardsIt() {
    String artifact = "/artifacts/maven/maven/eu/wohlben/qits/qits-eventstream/";
    assertNull(PublishCoordinates.of(artifact + "maven-metadata.xml"));
    assertNull(PublishCoordinates.of(artifact + "maven-metadata.xml.sha1"));
    assertNull(PublishCoordinates.of(artifact + "1.0.0-SNAPSHOT/maven-metadata.xml"));
  }

  @Test
  void anUnparseableMavenPathIsLeftToTheRoute() {
    assertNull(PublishCoordinates.of("/artifacts/maven/maven/x.jar"));
    assertNull(PublishCoordinates.of("/artifacts/maven/maven"));
  }

  @Test
  void npmNamesThePackageInEitherSpelling() {
    Coordinate scoped = new Coordinate("npm", "@qits/ui-components");
    assertEquals(scoped, PublishCoordinates.of("/artifacts/npm/npm/@qits%2fui-components"));
    assertEquals(scoped, PublishCoordinates.of("/artifacts/npm/npm/@qits%2Fui-components"));
    assertEquals(scoped, PublishCoordinates.of("/artifacts/npm/npm/@qits/ui-components"));
    assertEquals(
        scoped,
        PublishCoordinates.of("/artifacts/npm/npm/-/package/@qits%2fui-components/dist-tags/main"));
    assertEquals(
        new Coordinate("npm", "left-pad"), PublishCoordinates.of("/artifacts/npm/npm/left-pad"));
    assertNull(PublishCoordinates.of("/artifacts/npm/npm/-/ping"));
  }

  @Test
  void goNamesTheUnescapedModulePath() {
    assertEquals(
        new Coordinate("go", "qits.wohlben.eu/qits-system-golib"),
        PublishCoordinates.of("/artifacts/go/go/qits.wohlben.eu/qits-system-golib/@v/v1.0.0.zip"));
    assertEquals(
        new Coordinate("go", "github.com/BurntSushi/toml"),
        PublishCoordinates.of("/artifacts/go/go/github.com/!burnt!sushi/toml/@v/v1.0.0.mod"));
    assertNull(PublishCoordinates.of("/artifacts/go/go/qits.wohlben.eu/x/@latest"));
  }

  @Test
  void anSbomNamesThePackageItDescribes() {
    assertEquals(
        new Coordinate("maven", "eu.wohlben.qits:qits-eventstream"),
        PublishCoordinates.of("/artifacts/sboms/maven/eu.wohlben.qits%3Aqits-eventstream/-/1.0.0"));
    assertEquals(
        new Coordinate("npm", "@qits/ui-components"),
        PublishCoordinates.of("/artifacts/sboms/npm/%40qits%2Fui-components/-/1.0.0"));
    assertEquals(
        new Coordinate("docker", "qits/qits-artifacts"),
        PublishCoordinates.of("/artifacts/sboms/docker/qits/qits-artifacts/-/1.0.0"));
  }

  @Test
  void theOtherSurfacesNameNothing() {
    assertNull(PublishCoordinates.of("/v2/qits/x/blobs/uploads/"));
    assertNull(PublishCoordinates.of("/artifacts/docs/docs/x/-/1.0.0"));
    assertNull(PublishCoordinates.of("/artifacts/daemons/qits-ci-daemon/1.0.0"));
  }

  @Test
  void theRefusalNamesTheClaimTheCoordinateAndTheOwner() {
    String refusal =
        PublishGuard.foreignRefusal("repo-b", new Coordinate("maven", "g:a"), "repo-a");
    assertTrue(refusal.contains("repository claim repo-b"), refusal);
    assertTrue(refusal.contains("maven g:a"), refusal);
    assertTrue(refusal.contains("repo-a"), refusal);
  }
}
