package eu.wohlben.qits.artifacts.dto;

import java.time.Instant;

/**
 * Which release request produced one released version (qits-2990), as the release-origin door
 * answers it. Named by logical id only (qits-2909).
 *
 * @param packageType as qits-ci names it, lowercased: {@code maven}, {@code npm}, {@code docker}...
 * @param packageName registry-unqualified, as the release named it
 * @param releaseRequestQualifiedId {@code <repository>-rr-<n>}; null when the release carried
 *     none (an older event, a manual release)
 * @param repositoryName the released repository's name; null when the release carried none
 * @param recordedAt when this service first recorded the release
 */
public record ReleaseOriginSummary(
    String packageType,
    String packageName,
    String version,
    String releaseRequestQualifiedId,
    String repositoryName,
    Instant recordedAt) {}
