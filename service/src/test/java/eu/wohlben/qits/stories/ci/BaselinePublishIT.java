package eu.wohlben.qits.stories.ci;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import eu.wohlben.qits.userflows.report.ReportAssertions;
import eu.wohlben.qits.userflows.report.UserflowReport;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.TestProfile;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * The {@code ci-baselines} category's producer (qits-3013): a release-request regeneration step
 * uploads the test baselines it produced — a screenshot, an HTML freeze, the JSON manifest — into
 * the seeded {@code ci-baselines} repository instead of committing them to git, and the consumer's
 * tree keeps only the digests.
 *
 * <p>Two keys are required, the repository and the file's path in it ({@link
 * StoryMedia#baselineHeaders}); the upload is {@code qits:ci-run}'s alone, like every CI-media
 * intake. The fourth request re-uploads the screenshot: an unchanged baseline answers {@code
 * existing: true} with the same id, which is what makes regenerating thousands of files that mostly
 * did not change cost one round trip each and no bytes.
 */
@QuarkusIntegrationTest
@TestProfile(PackagedProcessIT.TargetDirState.class)
@EnabledIf("eu.wohlben.qits.stories.support.Cli#curlPresent")
public class BaselinePublishIT {

  static final String CATEGORY = "ci-baselines";
  static final String SLUG = "a-regeneration-step-publishes-its-test-baselines";

  /** The seeded repository row this category's whole chain addresses. */
  public static final String REPOSITORY = "ci-baselines";

  /** The machine identity the upload is answered for. */
  public static final String PUBLISHER = "story-regeneration";

  /** The repository the baselines belong to. */
  public static final String SOURCE = "qits-landing-app";

  /** The screenshot's path in that repository's tree — what the fetch story asks for. */
  public static final String SCREENSHOT_PATH = "baselines/projects/list.png";

  static final String FREEZE_PATH = "baselines/projects/list.html";
  static final String MANIFEST_PATH = "baselines/manifest.json";

  static final int WIDTH = 1280;
  static final int HEIGHT = 720;

  /** Distinct content, so this blob is this story's rather than another case's already-stored one. */
  private static final int SALT = 0xBA5E;

  static final String ACTOR = "a regeneration step";

  /** The intake's wire path, as the launched process' access log spells it. */
  public static final String BLOBS_PATH =
      StoryTarget.API_PATH + "/repositories/" + REPOSITORY + "/blobs";

  private static final ObjectMapper JSON = new ObjectMapper();

  @TestHTTPResource("/")
  URL root;

  @UserStory(value = "A regeneration step publishes its test baselines", category = "ci-baselines")
  @UserStoryDescription(
      """
      A release request's regeneration step produced new test baselines for qits-landing-app — a
      screenshot, the HTML freeze beside it and the JSON manifest that indexes them. Instead of
      committing them, it posts each one as a CI run, naming the repository and the file's path,
      and keeps the content id the store answers with: the SHA-256 of the bytes. Posting an
      unchanged file again answers the same id and `existing: true`, so a regeneration that
      changed three files out of thousands stores three. Nothing of this repository is ever
      garbage-collected, because every released tag of the consumer names its baselines forever.
      """)
  void aRegenerationStepPublishesItsBaselines(
      Interactions story, Commands commands, UserflowContext context) throws IOException {
    StoryTarget target = new StoryTarget(root);
    AccessLogSource.attribute(ACTOR, NetworkEdge.HTTP);

    Path work = commands.workDir();
    byte[] png = StoryMedia.png(WIDTH, HEIGHT, SALT);
    Files.write(work.resolve("list.png"), png);
    Files.writeString(
        work.resolve("list.html"),
        "<html><body><h1>Projects</h1><svg width=\"16\"></svg></body></html>",
        StandardCharsets.UTF_8);
    Files.writeString(
        work.resolve("manifest.json"),
        "{\"" + SCREENSHOT_PATH + "\":\"" + StoryMedia.sha256Hex(png) + "\"}",
        StandardCharsets.UTF_8);
    story.note("the regeneration step produced a screenshot, its freeze and the manifest")
        .as("baselines-regenerated");

    String id = publish(commands, target, "image/png", SCREENSHOT_PATH, "list.png", "png.json");
    assertEquals(StoryMedia.sha256Hex(png), id, "the id is the sha256 of the bytes");
    assertFalse(existing(work, "png.json"), "no earlier case in this run holds these bytes");
    story.note("the screenshot is stored under its digest").as("screenshot-published");

    publish(commands, target, "text/html", FREEZE_PATH, "list.html", "html.json");
    publish(commands, target, "application/json", MANIFEST_PATH, "manifest.json", "manifest.json.out");
    story.note("the freeze and the manifest are stored the same way").as("text-published");

    String again =
        publish(commands, target, "image/png", SCREENSHOT_PATH, "list.png", "png-again.json");
    assertEquals(id, again, "the same bytes are the same id");
    assertTrue(existing(work, "png-again.json"), "an unchanged baseline stores nothing new");
    story
        .note("an unchanged baseline answers existing: true, so regenerating it costs no bytes")
        .as("unchanged-recognised");
    AccessLogSource.awaitLogged("POST " + BLOBS_PATH);

    context.put("story.ci-baselines.id", id);
    context.put("story.ci-baselines.source", SOURCE);
    context.put("story.ci-baselines.path", SCREENSHOT_PATH);
  }

  private String publish(
      Commands commands,
      StoryTarget target,
      String mediaType,
      String path,
      String file,
      String receipt)
      throws IOException {
    Map<String, String> meta = StoryMedia.baselineHeaders(SOURCE, path);
    commands
        .run(
            "{} -sS -X POST -H 'Expect:' -H {} -H {} -H {} -H {}"
                + " --data-binary @{} -o {} -w %{http_code} {}",
            Cli.curl(),
            "Content-Type: " + mediaType,
            header(meta, "git.repository.name"),
            header(meta, "qits.path"),
            StoryIdentities.authorizationHeader(commands, StoryIdentities.ciRun(PUBLISHER)),
            file,
            receipt,
            target.apiBase() + "/repositories/" + REPOSITORY + "/blobs");
    assertEquals("201", commands.lastOutput().strip(), "the publish status of " + path);
    return JSON.readTree(Files.readString(commands.workDir().resolve(receipt)))
        .path("id")
        .asText();
  }

  private static boolean existing(Path work, String receipt) throws IOException {
    JsonNode node = JSON.readTree(Files.readString(work.resolve(receipt)));
    return node.path("existing").asBoolean();
  }

  static String header(Map<String, String> headers, String key) {
    String name = "X-Artifacts-Meta-" + key;
    return name + ": " + headers.get(name);
  }

  @AfterAll
  static void storyReportIsComplete() {
    if (!Cli.curlPresent()) {
      return;
    }
    ReportAssertions.assertComplete(CATEGORY, SLUG, UserflowReport.PASSED);
    ReportAssertions.assertStepId(CATEGORY, SLUG, "baselines-regenerated");
    ReportAssertions.assertStepId(CATEGORY, SLUG, "screenshot-published");
    ReportAssertions.assertStepId(CATEGORY, SLUG, "text-published");
    ReportAssertions.assertStepId(CATEGORY, SLUG, "unchanged-recognised");
    ReportAssertions.assertCommand(CATEGORY, SLUG, "-X POST", 0);
    ReportAssertions.assertEdge(
        CATEGORY,
        SLUG,
        NetworkEdge.HTTP,
        ACTOR,
        AccessLogSource.SERVICE,
        "POST " + BLOBS_PATH + " -> 201");
    ReportAssertions.assertOnlyEdgesFrom(CATEGORY, SLUG, List.of(ACTOR));
  }
}
