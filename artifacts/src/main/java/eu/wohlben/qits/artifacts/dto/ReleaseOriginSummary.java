package eu.wohlben.qits.artifacts.dto;

import java.time.Instant;
import java.util.List;

/**
 * Which release request produced one released version (qits-2990), as the release-origin door
 * answers it. Named by logical id only (qits-2909).
 *
 * @param packageType as qits-ci names it, lowercased: {@code maven}, {@code npm}, {@code docker}...
 * @param packageName registry-unqualified, as the release named it
 * @param releaseRequestQualifiedId {@code <repository>-rr-<n>}; null when the release carried
 *     none (an older event, a manual release), or when no upload of the version is recorded and
 *     only vouches are
 * @param repositoryName the released repository's name; null when the release carried none, or
 *     when no upload of the version is recorded and only vouches are
 * @param recordedAt when this service first recorded the release — for a version with vouches
 *     only, when it first recorded a vouch
 * @param vouchedBy the repositories that declared this version current since (qits-3598, qits-ci's
 *     {@code SoftwareReleaseUnchanged}), sorted by name; empty when none did
 */
public record ReleaseOriginSummary(
    String packageType,
    String packageName,
    String version,
    String releaseRequestQualifiedId,
    String repositoryName,
    Instant recordedAt,
    List<String> vouchedBy) {}
