package eu.wohlben.qits.artifacts.gc;

import eu.wohlben.qits.artifacts.control.DaemonBinariesProfile;
import eu.wohlben.qits.artifacts.control.DaemonRegistryCollection;
import eu.wohlben.qits.artifacts.control.DocsProfile;
import eu.wohlben.qits.artifacts.control.DocsRegistryCollection;
import eu.wohlben.qits.artifacts.control.MavenLayout;
import eu.wohlben.qits.artifacts.control.MavenPackagesProfile;
import eu.wohlben.qits.artifacts.control.MavenRegistryCollection;
import eu.wohlben.qits.artifacts.control.NpmPackagesProfile;
import eu.wohlben.qits.artifacts.control.NpmRegistryCollection;
import eu.wohlben.qits.artifacts.control.OciImagesProfile;
import eu.wohlben.qits.artifacts.control.OciRegistryCollection;
import eu.wohlben.qits.artifacts.control.SbomProfile;
import eu.wohlben.qits.artifacts.control.SbomRegistryCollection;
import eu.wohlben.qits.artifacts.entity.ContentHash;
import eu.wohlben.qits.artifacts.entity.DaemonBinary;
import eu.wohlben.qits.artifacts.entity.DocsSite;
import eu.wohlben.qits.artifacts.entity.DocsSiteId;
import eu.wohlben.qits.artifacts.entity.NpmDistTag;
import eu.wohlben.qits.artifacts.entity.OciManifest;
import eu.wohlben.qits.artifacts.entity.OciTag;
import eu.wohlben.qits.artifacts.entity.ReleaseOrigin;
import eu.wohlben.qits.artifacts.entity.ReleaseVouch;
import eu.wohlben.qits.artifacts.entity.SbomDocument;
import eu.wohlben.qits.artifacts.gc.dto.ApplicationPurgeReport;
import eu.wohlben.qits.artifacts.gc.dto.PurgedPackage;
import eu.wohlben.qits.artifacts.persistence.ContentHashRepository;
import eu.wohlben.qits.artifacts.persistence.DaemonBinaryRepository;
import eu.wohlben.qits.artifacts.persistence.DocsSiteRepository;
import eu.wohlben.qits.artifacts.persistence.MavenArtifactRepository;
import eu.wohlben.qits.artifacts.persistence.NpmDistTagRepository;
import eu.wohlben.qits.artifacts.persistence.NpmVersionRepository;
import eu.wohlben.qits.artifacts.persistence.OciManifestRepository;
import eu.wohlben.qits.artifacts.persistence.OciTagRepository;
import eu.wohlben.qits.artifacts.persistence.ReleaseOriginRepository;
import eu.wohlben.qits.artifacts.persistence.ReleaseVouchRepository;
import eu.wohlben.qits.artifacts.persistence.SbomDocumentRepository;
import eu.wohlben.qits.blobstore.control.MetadataKeys;
import eu.wohlben.qits.blobstore.entity.ArtifactRepository;
import eu.wohlben.qits.blobstore.error.BadRequestException;
import eu.wohlben.qits.blobstore.persistence.ArtifactRepositoryRepository;
import io.quarkus.logging.Log;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Removes what a retired application's repositories published, across every store type (qits-1941)
 * — the decommission behind {@code POST /applications/{application}/purge}.
 *
 * <p><b>Not a collector, and it shares none of the collector's judgement.</b> No grace window, no
 * pin, no belt and no closure is asked: retiring an application is an explicit decision that its
 * packages are gone, and a keep-set exists to protect what something still uses. What it shares
 * with the GC is the <em>mechanism</em> — every row leaves through the same narrow collection door
 * the type's adapter uses, so the tombstone, the cascades and the dist-tag and tag refusals hold
 * exactly as they do for a sweep. Blobs are not touched: a row-less blob is {@link BlobSweep}'s on
 * a later run, where the whole-store census decides whether anything else still names it. It lives
 * in this module because this is the one that may already see every door.
 *
 * <p><b>A name makes a package a candidate; the repositories recorded for each version decide it
 * (qits-3406, qits-3598).</b> A package name is not owned: when a Java repository retires, a Go
 * repository may already publish under the same name ({@code qits-githost-golden-masters}), and a
 * rule that took every version of a matched name took the live repository's packages with it. Nor
 * is a version owned by whoever uploaded it: when the live repository's release was unchanged since
 * that version, qits-ci uploaded nothing and declared the existing version current — the live
 * repository's current version is then one the retired repository uploaded. So each candidate
 * version has a set of <b>recorded repositories</b>, as the store recorded them:
 *
 * <ul>
 *   <li>its <b>publisher</b> — {@code release_origin}, qits-ci's {@code SoftwareRelease}, keyed
 *       {@code (type, name, version)}: {@code maven} + {@code groupId:artifactId}, {@code npm} +
 *       {@code @qits/<name>}, {@code docker} + {@code <images-repository>/<image>}, {@code docs} +
 *       the site, {@code daemon} + the daemon. For docs the version's own {@link
 *       MetadataKeys#GIT_REPOSITORY_NAME} wins over the {@code release_origin} row: it travelled
 *       with the bundle;
 *   <li>plus every <b>voucher</b> — {@code release_vouch}, qits-ci's {@code
 *       SoftwareReleaseUnchanged}, keyed by the same {@code (type, name, version)} spelling: each
 *       repository that declared the version current since.
 * </ul>
 *
 * <p>A version goes only when that set is non-empty and <b>every</b> member is a repository the
 * request names. One an unnamed repository published or vouched for <b>stays</b>, logged at INFO
 * naming that repository — it is still someone's current version. One with no recorded repository
 * at all (no row, or a row without a repository, and no vouch) <b>stays</b> and is logged at WARN:
 * an unattributed version is not evidence of the retired application, and a purge cannot be undone.
 * A version vouched for by named repositories only goes even without an origin row. A request
 * naming no repository therefore removes nothing — the application's name alone attributes no
 * version.
 *
 * <p><b>Two sources of candidates.</b> First, every package whose {@code release_origin} names a
 * repository the request names, whatever the package is called, in every store type (qits-3629:
 * {@code qits-workspaces-runner-daemon} published {@code
 * eu.wohlben.qits:qits-workspaces-runner-protocol}, which matches no naming rule). Second, a naming
 * convention, which still finds a docs version attributed only by its metadata and a content hash
 * or SBOM that outlived its package. Either way, each version is judged as above. The convention is
 * an equality, never a prefix ({@code qits-system} is a prefix of other repositories' names). With
 * {@code A} the application and {@code R} each repository named:
 *
 * <ul>
 *   <li><b>docs</b> — every site {@code @<scope>/<A>} or {@code @<scope>/<R>} (changelogs, contracts
 *       and userflows alike), plus every site one of whose versions carries {@code R} as its {@link
 *       MetadataKeys#GIT_REPOSITORY_NAME}. Only the versions {@code R} published go.
 *   <li><b>maven</b> — {@code eu.wohlben.qits} artifacts {@code <A>-golden-masters}, {@code <A>},
 *       {@code <R>}, {@code <R>-pacts-<provider>} (R as the consumer) and {@code
 *       <consumer>-pacts-<R>} (R as the provider). A removed version takes its files and its content
 *       hash; a content hash whose files are gone is judged by its own version's recorded
 *       repositories. The artifact-level files ({@code maven-metadata.xml} and its checksums, the
 *       paths {@link MavenLayout#parse} cannot read) go only with the artifact's last version. A {@code
 *       <consumer>-pacts-<R>} artifact is published by the consumer, so naming {@code R} alone
 *       leaves it standing.
 *   <li><b>npm</b> — {@code @qits/<A'>-golden-masters}, {@code @qits/<A>}, {@code @qits/<A'>} and
 *       {@code @qits/<R>}, where {@code A'} is {@code A} without one leading {@code qits-}. A
 *       removed version takes the dist-tags that name it first (the door refuses a version a tag
 *       names) and its content hash; every other dist-tag stays. The door writes a tombstone per
 *       version, which is right — a decommissioned coordinate must never come to mean other bytes.
 *   <li><b>oci</b> — the image {@code <A>} in every images repository, judged per tag. When every
 *       tag goes, every manifest of the image goes as well; when one survives, only the manifests a
 *       removed tag named and no surviving tag names go, and every other untagged manifest stays.
 *       An image with no tag at all has no recorded repository and keeps its manifests.
 *   <li><b>daemon</b> — the daemons {@code <A>} and {@code <R>}.
 *   <li><b>sbom</b> — every document describing a package the rules above name ({@code maven} as
 *       {@code groupId:artifactId}, {@code npm}), the image ({@code docker}, {@code
 *       <images-repository>/<A>}) or a daemon {@code <A>}/{@code <R>}, judged by the recorded
 *       repositories of the coordinate it describes. Matched by the same rules rather than by what
 *       was removed this call, so a document whose artifact is already gone still goes.
 * </ul>
 *
 * <p>The report lists a package only when something of it was removed, with exactly the versions
 * removed.
 *
 * <p><b>Idempotent by construction.</b> Everything is re-derived from the rows standing now, so a
 * second call finds nothing and answers an empty list. Each package is removed in a transaction of
 * its own: a failure part way leaves every package whole or gone, and the next call takes the rest.
 */
@Singleton
public class ApplicationPurge {

  /** The one spelling an application or repository name may have here: lower-case, dashed. */
  static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9-]*");

  /** The platform's own maven group; nothing outside it is an application's to purge. */
  static final String MAVEN_GROUP = "eu.wohlben.qits";

  /** The {@code content_hash.ecosystem} spellings, as the ledger and the GC adapters write them. */
  private static final String MAVEN_ECOSYSTEM = "maven";

  private static final String NPM_ECOSYSTEM = "npm";
  private static final String MAVEN_GROUP_PATH = MAVEN_GROUP.replace('.', '/');
  private static final String NPM_SCOPE = "@qits/";
  private static final String PACTS = "-pacts-";
  private static final String GOLDEN_MASTERS = "-golden-masters";

  /** The {@code release_origin.package_type} spellings, lower-case as the listener stores them. */
  private static final String DOCS_ORIGIN = "docs";

  private static final String MAVEN_ORIGIN = "maven";
  private static final String NPM_ORIGIN = "npm";
  private static final String DOCKER_ORIGIN = "docker";
  private static final String DAEMON_ORIGIN = "daemon";

  private static final Comparator<PurgedPackage> ORDER =
      Comparator.comparing(PurgedPackage::type)
          .thenComparing(PurgedPackage::repository)
          .thenComparing(PurgedPackage::name);

  @Inject ArtifactRepositoryRepository repositories;
  @Inject DocsSiteRepository docsSites;
  @Inject DocsRegistryCollection docs;
  @Inject MavenArtifactRepository mavenArtifacts;
  @Inject MavenRegistryCollection maven;
  @Inject NpmVersionRepository npmVersions;
  @Inject NpmDistTagRepository npmDistTags;
  @Inject NpmRegistryCollection npm;
  @Inject OciTagRepository ociTags;
  @Inject OciManifestRepository ociManifests;
  @Inject OciRegistryCollection oci;
  @Inject DaemonBinaryRepository daemonBinaries;
  @Inject DaemonRegistryCollection daemons;
  @Inject SbomDocumentRepository sbomDocuments;
  @Inject SbomRegistryCollection sboms;
  @Inject ContentHashRepository contentHashes;
  @Inject ReleaseOriginRepository releaseOrigins;
  @Inject ReleaseVouchRepository releaseVouches;

  /**
   * Removes every candidate version of {@code application} and {@code repositoryNames} that only
   * {@code repositoryNames} published or vouched for, and says what went.
   *
   * @throws BadRequestException a name that is not {@link #NAME} — a blank or odd one could only
   *     ever match by accident
   */
  public ApplicationPurgeReport purge(String application, List<String> repositoryNames) {
    requireName("application", application);
    Set<String> named = new TreeSet<>();
    for (String repository : repositoryNames == null ? List.<String>of() : repositoryNames) {
      requireName("repository", repository);
      named.add(repository);
    }
    if (named.isEmpty()) {
      // Only a named repository's records attribute a version, so there is nothing to judge.
      Log.infof("application purge of %s names no repository: nothing is removed", application);
      return new ApplicationPurgeReport(application, List.of());
    }
    Targets targets =
        new Targets(application, named, releaseOrigins.packagesPublishedBy(named));

    List<ArtifactRepository> stores = repositories.listAll();
    List<String> imageRepositories = namesOf(stores, OciImagesProfile.KEY);
    List<PurgedPackage> removed = new ArrayList<>();
    for (String repository : namesOf(stores, DocsProfile.KEY)) {
      purgeDocs(repository, targets, removed);
    }
    for (String repository : namesOf(stores, MavenPackagesProfile.KEY)) {
      purgeMaven(repository, targets, removed);
    }
    for (String repository : namesOf(stores, NpmPackagesProfile.KEY)) {
      purgeNpm(repository, targets, removed);
    }
    for (String repository : imageRepositories) {
      for (String image : targets.images(repository)) {
        purgeImage(repository, image, targets, removed);
      }
    }
    for (String repository : namesOf(stores, DaemonBinariesProfile.KEY)) {
      purgeDaemons(repository, targets, removed);
    }
    for (String repository : namesOf(stores, SbomProfile.KEY)) {
      purgeSboms(repository, targets, imageRepositories, removed);
    }
    removed.sort(ORDER);
    return new ApplicationPurgeReport(application, List.copyOf(removed));
  }

  private static void requireName(String what, String value) {
    if (value == null || !NAME.matcher(value).matches()) {
      throw new BadRequestException(
          "the " + what + " to purge must match " + NAME.pattern() + ", got '" + value + "'");
    }
  }

  // --- the recorded repositories -------------------------------------------------------------

  /**
   * Every recorded version of one package: the repository that published it (null where the row
   * names none) and the repositories that vouched for it. One select per table per package rather
   * than one per version.
   */
  private Recorded recorded(String packageType, String packageName) {
    String type = packageType.toLowerCase(Locale.ROOT);
    Map<String, String> publishers = new HashMap<>();
    for (ReleaseOrigin row :
        releaseOrigins.<ReleaseOrigin>list(
            "packageType = ?1 and packageName = ?2", type, packageName)) {
      publishers.put(row.version, row.repositoryName);
    }
    Map<String, Set<String>> vouchers = new HashMap<>();
    for (ReleaseVouch row :
        releaseVouches.<ReleaseVouch>list(
            "packageType = ?1 and packageName = ?2", type, packageName)) {
      vouchers.computeIfAbsent(row.version, key -> new TreeSet<>()).add(row.repositoryName);
    }
    return new Recorded(publishers, vouchers);
  }

  /** One package's {@code release_origin} publishers and {@code release_vouch} vouchers. */
  private record Recorded(Map<String, String> publishers, Map<String, Set<String>> vouchers) {

    String publisher(String version) {
      return publishers.get(version);
    }

    Set<String> vouchers(String version) {
      return vouchers.getOrDefault(version, Set.of());
    }
  }

  /** {@link #recordedByNamedOnly} with the publisher as {@code release_origin} records it. */
  private static boolean recordedByNamedOnly(
      Targets targets, String type, String name, String version, Recorded recorded) {
    return recordedByNamedOnly(
        targets, type, name, version, recorded.publisher(version), recorded.vouchers(version));
  }

  /**
   * Whether a candidate version goes: it has recorded repositories — its publisher and its
   * vouchers — and every one of them is a repository the request names. A version nobody is
   * recorded for stays, and says so at WARN — it is the one case an operator may want to finish by
   * hand. One an unnamed repository published or vouched for stays, and says which at INFO: it is
   * that repository's version as much as the retired one's.
   */
  private static boolean recordedByNamedOnly(
      Targets targets,
      String type,
      String name,
      String version,
      String publisher,
      Set<String> vouchers) {
    Set<String> recorded = new TreeSet<>(vouchers);
    if (publisher != null) {
      recorded.add(publisher);
    }
    if (recorded.isEmpty()) {
      Log.warnf(
          "application purge of %s keeps %s %s %s: no publisher or vouch is recorded for it",
          targets.application(), type, name, version);
      return false;
    }
    Set<String> unnamed = new TreeSet<>(recorded);
    unnamed.removeAll(targets.repositories());
    if (!unnamed.isEmpty()) {
      Log.infof(
          "application purge of %s keeps %s %s %s: published or vouched for by %s, not named",
          targets.application(), type, name, version, String.join(", ", unnamed));
      return false;
    }
    return true;
  }

  // --- docs ------------------------------------------------------------------------------------

  private void purgeDocs(String repository, Targets targets, List<PurgedPackage> removed) {
    Map<DocsSiteId, String> publishedFrom =
        docsSites.metadataValues(repository, MetadataKeys.GIT_REPOSITORY_NAME);
    Set<String> sites = new TreeSet<>();
    for (String site : docsSites.listNames(repository)) {
      if (targets.namesSite(site) || targets.published(DOCS_ORIGIN).contains(site)) {
        sites.add(site);
      }
    }
    // A site published FROM a named repository is a candidate whatever it is called: the metadata
    // is the one place the bundle itself records where it came from.
    publishedFrom.forEach(
        (id, source) -> {
          if (targets.repositories().contains(source)) {
            sites.add(id.name);
          }
        });
    for (String site : sites) {
      Recorded recorded = recorded(DOCS_ORIGIN, site);
      List<String> versions =
          docsSites.listVersions(repository, site).stream()
              .map((DocsSite row) -> row.version)
              .filter(
                  version -> {
                    String source = publishedFrom.get(new DocsSiteId(repository, site, version));
                    String publisher = source != null ? source : recorded.publisher(version);
                    return recordedByNamedOnly(
                        targets,
                        DOCS_ORIGIN,
                        site,
                        version,
                        publisher,
                        recorded.vouchers(version));
                  })
              .sorted()
              .toList();
      if (versions.isEmpty()) {
        continue;
      }
      QuarkusTransaction.requiringNew()
          .run(() -> versions.forEach(version -> docs.collect(repository, site, version)));
      removed.add(new PurgedPackage("docs", repository, site, versions));
    }
  }

  // --- maven -----------------------------------------------------------------------------------

  private void purgeMaven(String repository, Targets targets, List<PurgedPackage> removed) {
    Map<String, MavenCandidate> byPackage = new TreeMap<>();
    for (String path : mavenArtifacts.listPaths(repository)) {
      MavenLayout.ArtifactPath parsed = MavenLayout.parse(path);
      String packageName =
          parsed == null
              ? artifactLevelOwner(path, targets)
              : parsed.groupId() + ":" + parsed.artifactId();
      if (packageName == null || !targets.namesMavenPackage(packageName)) {
        continue;
      }
      MavenCandidate candidate = byPackage.computeIfAbsent(packageName, key -> new MavenCandidate());
      if (parsed == null) {
        candidate.artifactLevelPaths.add(path);
      } else {
        candidate.pathsByVersion.computeIfAbsent(parsed.version(), key -> new ArrayList<>()).add(path);
      }
    }
    // A content hash can outlive its files; it describes a version this store no longer serves, and
    // is judged by that version's recorded repositories all the same.
    for (ContentHash row :
        contentHashes.<ContentHash>list(
            "repository = ?1 and ecosystem = ?2", repository, MAVEN_ECOSYSTEM)) {
      if (targets.namesMavenPackage(row.packageName)) {
        byPackage.computeIfAbsent(row.packageName, key -> new MavenCandidate()).hashed.add(row.version);
      }
    }
    byPackage.forEach(
        (packageName, candidate) -> {
          Recorded recorded = recorded(MAVEN_ORIGIN, packageName);
          Set<String> versions = new TreeSet<>(candidate.pathsByVersion.keySet());
          versions.addAll(candidate.hashed);
          List<String> going =
              versions.stream()
                  .filter(
                      version ->
                          recordedByNamedOnly(
                              targets, MAVEN_ORIGIN, packageName, version, recorded))
                  .toList();
          if (going.isEmpty()) {
            return;
          }
          List<String> paths = new ArrayList<>();
          going.forEach(version -> paths.addAll(candidate.pathsByVersion.getOrDefault(version, List.of())));
          // maven-metadata.xml lists the artifact's versions: it stays while one of them does.
          if (going.containsAll(candidate.pathsByVersion.keySet())) {
            paths.addAll(candidate.artifactLevelPaths);
          }
          // One transaction for the artifact: half a coordinate is a broken resolve, the reason
          // MavenPackagesGcAdapter.delete wraps its coordinate the same way.
          QuarkusTransaction.requiringNew()
              .run(
                  () -> {
                    paths.forEach(path -> maven.collect(repository, path));
                    going.forEach(
                        version ->
                            contentHashes.deleteOne(
                                repository, MAVEN_ECOSYSTEM, packageName, version));
                  });
          removed.add(new PurgedPackage("maven", repository, packageName, going));
        });
  }

  /** One candidate artifact's rows: its files by version, its unparseable files, its hashes. */
  private static final class MavenCandidate {
    final Map<String, List<String>> pathsByVersion = new TreeMap<>();
    final List<String> artifactLevelPaths = new ArrayList<>();
    final Set<String> hashed = new TreeSet<>();
  }

  /**
   * The {@code groupId:artifactId} an artifact-level file ({@code maven-metadata.xml} and its
   * checksums, which {@link MavenLayout#parse} cannot read) belongs to, or null. A published
   * coordinate owns the files directly in its artifact directory; otherwise the segment after the
   * platform group names it, as {@link #platformArtifactIdOf} reads it.
   */
  private static String artifactLevelOwner(String path, Targets targets) {
    for (String packageName : targets.published(MAVEN_ORIGIN)) {
      int colon = packageName.indexOf(':');
      if (colon < 0) {
        continue;
      }
      String directory =
          packageName.substring(0, colon).replace('.', '/')
              + "/"
              + packageName.substring(colon + 1)
              + "/";
      if (path.startsWith(directory) && path.indexOf('/', directory.length()) < 0) {
        return packageName;
      }
    }
    String artifactId = platformArtifactIdOf(path);
    return artifactId == null ? null : MAVEN_GROUP + ":" + artifactId;
  }

  /**
   * The artifactId of a path in the platform's own group, or null for any other group. A path the
   * layout parses decides by its parsed group, so {@code eu/wohlben/qits/x/foo/1/foo-1.jar} is
   * {@code eu.wohlben.qits.x:foo} and never artifact {@code x}. What it cannot parse — the
   * artifact-level {@code maven-metadata.xml} and its checksums — is named by the segment after the
   * group.
   */
  static String platformArtifactIdOf(String path) {
    MavenLayout.ArtifactPath parsed = MavenLayout.parse(path);
    if (parsed != null) {
      return MAVEN_GROUP.equals(parsed.groupId()) ? parsed.artifactId() : null;
    }
    String[] segments = path.split("/");
    if (path.startsWith(MAVEN_GROUP_PATH + "/") && segments.length >= 5) {
      return segments[3];
    }
    return null;
  }

  private static String platformArtifactIdOfName(String packageName) {
    String prefix = MAVEN_GROUP + ":";
    return packageName.startsWith(prefix) ? packageName.substring(prefix.length()) : null;
  }

  // --- npm -------------------------------------------------------------------------------------

  private void purgeNpm(String repository, Targets targets, List<PurgedPackage> removed) {
    Set<String> candidates = new TreeSet<>(targets.npmPackages());
    candidates.addAll(targets.published(NPM_ORIGIN));
    for (String packageName : candidates) {
      Set<String> published = new TreeSet<>();
      for (Object[] row : npmVersions.listVersionRows(repository, packageName)) {
        published.add((String) row[0]);
      }
      Set<String> versions = new TreeSet<>(published);
      contentHashes
          .<ContentHash>list(
              "repository = ?1 and ecosystem = ?2 and packageName = ?3",
              repository,
              NPM_ECOSYSTEM,
              packageName)
          .forEach(hash -> versions.add(hash.version));
      if (versions.isEmpty()) {
        continue;
      }
      Recorded recorded = recorded(NPM_ORIGIN, packageName);
      List<String> going =
          versions.stream()
              .filter(
                  version ->
                      recordedByNamedOnly(targets, NPM_ORIGIN, packageName, version, recorded))
              .toList();
      if (going.isEmpty()) {
        continue;
      }
      List<String> tags =
          npmDistTags.listTags(repository, packageName).stream()
              .filter((NpmDistTag tag) -> going.contains(tag.version))
              .map((NpmDistTag tag) -> tag.tag)
              .toList();
      QuarkusTransaction.requiringNew()
          .run(
              () -> {
                // The tags naming a removed version first: collect refuses a version a dist-tag
                // still names, because a tag pointing at a version the packument no longer lists
                // is a broken package. A tag on a surviving version stays where it is.
                if (!tags.isEmpty()) {
                  npmDistTags.delete(
                      "repository = ?1 and packageName = ?2 and tag in ?3",
                      repository,
                      packageName,
                      tags);
                }
                going.stream()
                    .filter(published::contains)
                    .forEach(version -> npm.collect(repository, packageName, version));
                going.forEach(
                    version ->
                        contentHashes.deleteOne(repository, NPM_ECOSYSTEM, packageName, version));
              });
      removed.add(new PurgedPackage("npm", repository, packageName, going));
    }
  }

  // --- oci -------------------------------------------------------------------------------------

  private void purgeImage(
      String repository, String image, Targets targets, List<PurgedPackage> removed) {
    String packageName = repository + "/" + image;
    List<OciTag> tags = ociTags.listByImage(repository, image);
    List<String> digests =
        ociManifests.listByImage(repository, image).stream()
            .map((OciManifest m) -> m.digest)
            .toList();
    if (tags.isEmpty() && digests.isEmpty()) {
      return;
    }
    Recorded recorded = recorded(DOCKER_ORIGIN, packageName);
    List<OciTag> goingTags = new ArrayList<>();
    Set<String> survivingDigests = new TreeSet<>();
    for (OciTag tag : tags) {
      if (recordedByNamedOnly(targets, DOCKER_ORIGIN, packageName, tag.tag, recorded)) {
        goingTags.add(tag);
      } else {
        survivingDigests.add(tag.manifestDigest);
      }
    }
    List<String> goingDigests;
    if (!goingTags.isEmpty() && goingTags.size() == tags.size()) {
      // Every tag was named repositories' alone and none survives: the image is the retired
      // application's, untagged manifests and all. An image with no tag at all has no recorded
      // repository, so its manifests stay for the ordinary GC.
      goingDigests = digests;
    } else {
      // A tag survives, so the image is still someone's: only what the removed tags alone named.
      Set<String> named = new TreeSet<>();
      goingTags.forEach(tag -> named.add(tag.manifestDigest));
      named.removeAll(survivingDigests);
      goingDigests = digests.stream().filter(named::contains).toList();
    }
    if (goingTags.isEmpty() && goingDigests.isEmpty()) {
      return;
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // Tags first: collectManifest refuses a manifest a tag still names.
              goingTags.forEach(tag -> oci.collectTag(repository, image, tag.tag));
              goingDigests.forEach(digest -> oci.collectManifest(repository, image, digest));
            });
    Set<String> versions = new TreeSet<>();
    goingTags.forEach(tag -> versions.add(tag.tag));
    goingDigests.forEach(digest -> versions.add("sha256:" + digest));
    removed.add(new PurgedPackage("oci", repository, image, List.copyOf(versions)));
  }

  // --- daemon ----------------------------------------------------------------------------------

  private void purgeDaemons(String repository, Targets targets, List<PurgedPackage> removed) {
    for (String name : targets.daemons()) {
      List<String> versions =
          daemonBinaries.listVersions(repository, name).stream()
              .map((DaemonBinary row) -> row.version)
              .sorted()
              .toList();
      if (versions.isEmpty()) {
        continue;
      }
      Recorded recorded = recorded(DAEMON_ORIGIN, name);
      List<String> going =
          versions.stream()
              .filter(version -> recordedByNamedOnly(targets, DAEMON_ORIGIN, name, version, recorded))
              .toList();
      if (going.isEmpty()) {
        continue;
      }
      QuarkusTransaction.requiringNew()
          .run(() -> going.forEach(version -> daemons.collect(repository, name, version)));
      removed.add(new PurgedPackage("daemon", repository, name, going));
    }
  }

  // --- sbom ------------------------------------------------------------------------------------

  private void purgeSboms(
      String repository,
      Targets targets,
      List<String> imageRepositories,
      List<PurgedPackage> removed) {
    Map<String, Set<String>> versionsByPackage = new TreeMap<>();
    Map<String, Recorded> recordedByPackage = new HashMap<>();
    for (SbomDocument row : sbomDocuments.<SbomDocument>list("repository = ?1", repository)) {
      if (!targets.namesSbom(row.packageType, row.packageName, imageRepositories)) {
        continue;
      }
      // The document goes with the coordinate it describes: judged by that coordinate's recorded
      // repositories, spelled as the sbom row spells it, which is release_origin's and
      // release_vouch's spelling for every type.
      String described = row.packageType + "/" + row.packageName;
      Recorded recorded =
          recordedByPackage.computeIfAbsent(
              described, key -> recorded(row.packageType, row.packageName));
      if (recordedByNamedOnly(targets, row.packageType, row.packageName, row.version, recorded)) {
        versionsByPackage.computeIfAbsent(described, key -> new TreeSet<>()).add(row.version);
      }
    }
    versionsByPackage.forEach(
        (described, versions) -> {
          int slash = described.indexOf('/');
          String packageType = described.substring(0, slash);
          String packageName = described.substring(slash + 1);
          QuarkusTransaction.requiringNew()
              .run(
                  () ->
                      versions.forEach(
                          version -> sboms.collect(repository, packageType, packageName, version)));
          removed.add(new PurgedPackage("sbom", repository, described, List.copyOf(versions)));
        });
  }

  private static List<String> namesOf(List<ArtifactRepository> stores, String type) {
    return stores.stream()
        .filter(store -> type.equals(store.type))
        .map(store -> store.name)
        .sorted()
        .toList();
  }

  /**
   * The application, the repositories named with it, every package {@code release_origin} records
   * one of them as publishing ({@code publishedByType}, by package type), and the naming rules.
   */
  record Targets(
      String application, Set<String> repositories, Map<String, Set<String>> publishedByType) {

    /** Every package of {@code packageType} a named repository is recorded as publishing. */
    Set<String> published(String packageType) {
      return publishedByType.getOrDefault(packageType, Set.of());
    }

    /** A maven {@code groupId:artifactId} a publisher record or the convention names. */
    boolean namesMavenPackage(String packageName) {
      if (published(MAVEN_ORIGIN).contains(packageName)) {
        return true;
      }
      String artifactId = platformArtifactIdOfName(packageName);
      return artifactId != null && namesMavenArtifact(artifactId);
    }

    /** The image {@code <A>}, and every image of {@code imagesRepository} a publisher record names. */
    Set<String> images(String imagesRepository) {
      Set<String> images = new TreeSet<>();
      images.add(application);
      String prefix = imagesRepository + "/";
      for (String packageName : published(DOCKER_ORIGIN)) {
        if (packageName.startsWith(prefix) && packageName.length() > prefix.length()) {
          images.add(packageName.substring(prefix.length()));
        }
      }
      return images;
    }

    /** The daemons {@code <A>} and {@code <R>}, and every daemon a publisher record names. */
    Set<String> daemons() {
      Set<String> names = new TreeSet<>(repositories);
      names.add(application);
      names.addAll(published(DAEMON_ORIGIN));
      return names;
    }

    /** {@code @<scope>/<A>} or {@code @<scope>/<R>}: the part after the first slash, exactly. */
    boolean namesSite(String site) {
      int slash = site.indexOf('/');
      if (!site.startsWith("@") || slash < 2) {
        return false;
      }
      String name = site.substring(slash + 1);
      return name.equals(application) || repositories.contains(name);
    }

    boolean namesMavenArtifact(String artifactId) {
      if (artifactId.equals(application)
          || artifactId.equals(application + GOLDEN_MASTERS)
          || repositories.contains(artifactId)) {
        return true;
      }
      for (String repository : repositories) {
        String asConsumer = repository + PACTS;
        String asProvider = PACTS + repository;
        if ((artifactId.startsWith(asConsumer) && artifactId.length() > asConsumer.length())
            || (artifactId.endsWith(asProvider) && artifactId.length() > asProvider.length())) {
          return true;
        }
      }
      return false;
    }

    Set<String> npmPackages() {
      String bare = application.startsWith("qits-") ? application.substring(5) : application;
      Set<String> names = new LinkedHashSet<>();
      names.add(NPM_SCOPE + bare + GOLDEN_MASTERS);
      names.add(NPM_SCOPE + application);
      names.add(NPM_SCOPE + bare);
      repositories.forEach(repository -> names.add(NPM_SCOPE + repository));
      return names;
    }

    boolean namesSbom(String packageType, String packageName, List<String> imageRepositories) {
      if (published(packageType).contains(packageName)) {
        return true;
      }
      return switch (packageType) {
        case "maven" -> namesMavenPackage(packageName);
        case "npm" -> npmPackages().contains(packageName);
        case "docker" ->
            imageRepositories.stream()
                .anyMatch(images -> packageName.equals(images + "/" + application));
        case "daemon" -> packageName.equals(application) || repositories.contains(packageName);
        default -> false;
      };
    }
  }
}
