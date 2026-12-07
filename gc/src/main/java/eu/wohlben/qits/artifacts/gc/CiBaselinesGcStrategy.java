package eu.wohlben.qits.artifacts.gc;

import eu.wohlben.qits.artifacts.control.LiveBlobCensus;
import eu.wohlben.qits.blobstore.control.CiBaselinesProfile;
import jakarta.inject.Singleton;
import java.util.List;
import java.util.Set;

/**
 * The baselines rule: nothing of {@code ci-baselines} is ever deleted (qits-3013).
 *
 * <p>qits-landing-app's regenerated test baselines live here instead of in git, and the consumer's
 * tree names each one by its SHA-256. Every released tag of the consumer keeps naming the blobs it
 * was built against forever, so no record is ever garbage: a collected baseline is a tag whose QA
 * build can no longer be reproduced. That is a rule, not a stub — unlike {@link
 * CiScreenshotsGcStrategy} and {@link CiVideosGcStrategy} this class does not refuse once rows
 * exist, because rows existing is its normal state, and a refusal on every run would read as a fault
 * on every report.
 *
 * <p>The plan keeps the type's whole census set ({@code artifact_record.blob_id} of every
 * {@code ci-baselines} repository, which {@link LiveBlobCensus} reads for every repository row), so
 * {@link BlobSweep} sees every baseline blob as retained and never reaches its unlink — even where
 * the same bytes are also released by another type (a font a docs bundle also carried). It condemns
 * nothing, so the default {@link GcStrategy#apply} deletes nothing. Configured {@code excluded} in
 * the {@code gc} jar's config, and the report says so on this type's line as well as in the echo.
 *
 * <p>Deliberately its own class rather than a shared "keep everything" base with the two CI stubs:
 * their rules are still to be designed, this one is final.
 *
 * <p>{@code @Singleton} for the report's sake, as every strategy here.
 */
@Singleton
public class CiBaselinesGcStrategy implements GcStrategy {

  static final String NOTE =
      "permanent: every released tag of the consumer names its baselines by SHA-256, so no"
          + " record of this type is ever collected and every blob it names is kept.";

  @Override
  public String type() {
    return CiBaselinesProfile.KEY;
  }

  @Override
  public String note() {
    return NOTE;
  }

  @Override
  public Plan plan(LiveBlobCensus.Census census, GcPins pins) {
    // No kept identities listed: the type holds thousands of records a day, and the report is read
    // by a person. The live set is what protects the bytes, and it is the census's, verbatim.
    return Plan.nothingDies(List.of(), Set.copyOf(census.live(CiBaselinesProfile.KEY).keySet()));
  }
}
