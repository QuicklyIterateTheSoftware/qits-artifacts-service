-- Which release request produced each released version (qits-2990). Filled by qits-artifacts'
-- durable SoftwareRelease listener from qits-ci's events and read back by GET
-- /artifacts/api/release-origins; nothing here derives or recomputes it.
--
-- Keyed by what the event names, (package_type, package_name, version), and NOT by a stored artifact
-- row: every package type qits-ci releases is recorded (maven, npm, docker, docs, go, ...), and a
-- version can be released without its bytes ever being browsable here. So there is no foreign key
-- to a version table or to artifact_repository, and GC never touches this table: it is a release
-- log, a few hundred bytes a release.
--
-- Logical ids only (qits-2909): the release request by its qualified id
-- (`<repository>-rr-<n>`), the repository by its name. Both are nullable, because an older event or
-- a manual release carries one or neither; a row is written only when at least one is present.
-- The listener's upsert fills a NULL column from a later event and never rewrites a recorded one.
--
-- package_name is varchar(1024) for content_hash's reason since V9: a Go module path, and a maven
-- coordinate is groupId AND artifactId in one value.
create table release_origin (
    package_type                 varchar(32)   not null,
    package_name                 varchar(1024) not null,
    version                      varchar(128)  not null,
    release_request_qualified_id varchar(255),
    repository_name              varchar(255),
    recorded_at                  timestamptz   not null,
    primary key (package_type, package_name, version),
    constraint ck_release_origin_named
        check (release_request_qualified_id is not null or repository_name is not null)
);
