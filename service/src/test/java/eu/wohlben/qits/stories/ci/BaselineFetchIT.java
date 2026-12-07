package eu.wohlben.qits.stories.ci;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.PackagedProcessIT;
import eu.wohlben.qits.stories.support.AccessLogSource;
import eu.wohlben.qits.stories.support.Cli;
import eu.wohlben.qits.stories.support.StoryIdentities;
import eu.wohlben.qits.stories.support.StoryMedia;
import eu.wohlben.qits.stories.support.StoryTarget;
import eu.wohlben.qits.userflows.Commands;
import eu.wohlben.qits.userflows.Interactions;
import eu.wohlben.qits.userflows.NetworkEdge;
import eu.wohlben.qits.userflows.UserStory;
import eu.wohlben.qits.userflows.UserStoryDescription;
import eu.wohlben.qits.userflows.UserflowContext;
import eu.wohlben.qits.userflows.UserflowPrecondition;
import eu.wohlben.qits.userflows.report.ReportAssertions;
import eu.wohlben.qits.userflows.report.UserflowReport;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.TestProfile;
import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * The consuming half of the baselines chain (qits-3013): a QA build of the consumer restores a
 * baseline its tree names, by content id, and checks the bytes against the id.
 *
 * <p>Two reads, both as the CI run that builds: the lookup by repository and path (what a
 * regeneration step does to learn the digest a path currently has) and the download by digest
 * (what a QA build does with the digest its checked-in index already holds).
 */
@QuarkusIntegrationTest
@TestProfile(PackagedProcessIT.TargetDirState.class)
@EnabledIf("eu.wohlben.qits.stories.support.Cli#curlPresent")
public class BaselineFetchIT {

  static final String CATEGORY = "ci-baselines";
  static final String SLUG = "a-qa-build-restores-a-baseline-by-its-digest";

  /** The reader: a CI run of the consumer. */
  static final String READER = "story-qa-build";

  static final String ACTOR = "a QA build";

  static String pathQuery(String source, String path) {
    return "?meta.git.repository.name=" + source + "&meta.qits.path=" + path;
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  @TestHTTPResource("/")
  URL root;

  @UserStory(value = "A QA build restores a baseline by its digest", category = "ci-baselines")
  @UserflowPrecondition(BaselinePublishIT.class)
  @UserStoryDescription(
      """
      A QA build of qits-landing-app needs the baselines its tree names. It looks one up by the
      repository and path it belongs to, takes the digest off the answer, downloads those bytes
      and checks them against the digest the id already is. The digest is all a released tag
      keeps, and the store keeps every baseline for good, so an old tag can be rebuilt years later.
      """)
  void aQaBuildRestoresABaseline(Interactions story, Commands commands, UserflowContext context)
      throws IOException {
    StoryTarget target = new StoryTarget(root);
    String published = context.require("story.ci-baselines.id", String.class);
    String source = context.require("story.ci-baselines.source", String.class);
    String path = context.require("story.ci-baselines.path", String.class);
    AccessLogSource.attribute(ACTOR, NetworkEdge.HTTP);

    Path work = commands.workDir();
    String blobs = target.apiBase() + "/repositories/" + BaselinePublishIT.REPOSITORY + "/blobs";

    commands
        .run(
            "{} -sS -H {} -o {} -w %{http_code} {}",
            Cli.curl(),
            StoryIdentities.authorizationHeader(commands, StoryIdentities.ciRun(READER)),
            "lookup.json",
            blobs + pathQuery(source, path))
        .as("baseline-looked-up");
    assertEquals("200", commands.lastOutput().strip(), "the lookup's status");
    JsonNode matched = JSON.readTree(Files.readString(work.resolve("lookup.json")));
    assertEquals(
        published,
        matched.path("records").get(0).path("id").asText(),
        "the path resolves to the digest the regeneration step published");

    commands
        .run(
            "{} -sS -f -H {} -o {} -w %{http_code} {}",
            Cli.curl(),
            StoryIdentities.authorizationHeader(commands, StoryIdentities.ciRun(READER)),
            "baseline.png",
            blobs + "/" + published)
        .as("baseline-downloaded");
    assertEquals("200", commands.lastOutput().strip(), "the download status");
    assertEquals(
        published,
        StoryMedia.sha256Hex(work.resolve("baseline.png")),
        "the bytes that arrived must hash to the id they were fetched by");
    story.note("the downloaded bytes hash to the id, which is the digest").as("bytes-verified");
    AccessLogSource.awaitLogged("GET " + BaselinePublishIT.BLOBS_PATH + "/");
  }

  @AfterAll
  static void storyReportIsComplete() {
    if (!Cli.curlPresent()) {
      return;
    }
    ReportAssertions.assertComplete(CATEGORY, SLUG, UserflowReport.PASSED);
    ReportAssertions.assertStepId(CATEGORY, SLUG, "baseline-looked-up");
    ReportAssertions.assertStepId(CATEGORY, SLUG, "baseline-downloaded");
    ReportAssertions.assertCommand(CATEGORY, SLUG, "baseline.png", 0);
    ReportAssertions.assertStepId(CATEGORY, SLUG, "bytes-verified");
    ReportAssertions.assertEdge(
        CATEGORY,
        SLUG,
        NetworkEdge.HTTP,
        ACTOR,
        AccessLogSource.SERVICE,
        "GET "
            + BaselinePublishIT.BLOBS_PATH
            + pathQuery(BaselinePublishIT.SOURCE, BaselinePublishIT.SCREENSHOT_PATH)
            + " -> 200");
    ReportAssertions.assertEdge(
        CATEGORY,
        SLUG,
        NetworkEdge.HTTP,
        ACTOR,
        AccessLogSource.SERVICE,
        "GET " + BaselinePublishIT.BLOBS_PATH + "/{digest} -> 200");
    ReportAssertions.assertEdgeCount(CATEGORY, SLUG, 2);
  }
}
