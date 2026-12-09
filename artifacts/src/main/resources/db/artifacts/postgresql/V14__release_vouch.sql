-- Which repositories declared an already-released version current (qits-3598). Filled by
-- qits-artifacts' durable SoftwareReleaseUnchanged listener from qits-ci's events, read by the
-- application purge and by GET /artifacts/api/release-origins; nothing here derives it.
--
-- release_origin says who UPLOADED a version's bytes; this table says who VOUCHED for them. With
-- `publish: if-changed`, a release whose content is identical to an existing version uploads
-- nothing and announces "unchanged since <that version>" instead — so when a second repository takes
-- over a package name with identical content (qits-workspaces-goservice after the Java service), the
-- old version, recorded as published by the retired repository, is the live repository's current
-- version too. The purge must not take it when only the retired repository is named, and this is the
-- row that tells it so.
--
-- Keyed like release_origin, by what the event names, plus the vouching repository: one version may
-- be vouched for by any number of repositories, each once. package_type is lowercased as the origin
-- listener stores it, package_name spelled as SoftwareRelease spells it, version is the event's
-- `unchangedSince` (the version declared current), never the vouching release's own version. No
-- foreign key to release_origin or to any version table: a version may be vouched for before or
-- without an origin row, and the GC never touches this table (a few hundred bytes a release).
--
-- Logical ids only (qits-2909): the repository by its name, the release request by its qualified id
-- (nullable — a manual release carries none). The listener's upsert fills a NULL request from a
-- later event and never rewrites a recorded one.
create table release_vouch (
    package_type                 varchar(32)   not null,
    package_name                 varchar(1024) not null,
    version                      varchar(128)  not null,
    repository_name              varchar(255)  not null,
    release_request_qualified_id varchar(255),
    recorded_at                  timestamptz   not null,
    primary key (package_type, package_name, version, repository_name)
);
