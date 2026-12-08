-- Which githost repository owns each published coordinate (qits-3549). A `qits:ci-run` token that
-- carries a `repository` claim (qits-release's step tokens, qits-3509) may publish only coordinates
-- that repository owns: the first such publish of a coordinate CLAIMS it, and a later one from
-- another repository is refused (or logged, with qits.artifacts.publish.ownership.mode=warn).
-- PublishGuard writes and reads it; a token with no claim neither reads nor writes a row.
--
-- Keyed like release_origin and content_hash, by (package_type, package_name) as a release names
-- it: maven `groupId:artifactId`, npm `@scope/name`, go the module path. An SBOM shares the row of
-- the package it describes, so publishing the SBOM of a coordinate needs the same owner. No foreign
-- key to any version table: a coordinate can be claimed before its first byte is stored here, and
-- the GC never touches this table (a few hundred bytes a coordinate).
--
-- repository_id is the githost's repository id, verbatim from the claim: an id, never a name, so a
-- renamed repository keeps what it owns.
--
-- NO BACKFILL, on purpose. Nothing stored today records the publishing repository's id —
-- release_origin carries the repository NAME, and only for releases qits-ci reported — and mapping a
-- name onto a githost id from here would be a guess. Every existing coordinate therefore starts
-- unclaimed and is claimed by the next claim-bearing publish of it. Releasing a wrong claim is a
-- row delete by a person.
create table publish_ownership (
    package_type  varchar(32)   not null,
    package_name  varchar(1024) not null,
    repository_id varchar(255)  not null,
    claimed_at    timestamptz   not null,
    primary key (package_type, package_name)
);
