-- Hosted Go modules (qits-3108): the GOPROXY protocol from qits-registries-go, at /artifacts/go.
--
-- Widened by RE-ENUMERATION, never by appending (V1's rule): the constraint is dropped by name and
-- re-added listing every key the profiles register as the tree stands, now nine with GO_MODULES.
-- GO_PROXY is NOT here: the cache half is qits-mirror's, and its profile is excluded from bean
-- discovery in this service, exactly like the other three cache types.
alter table artifact_repository drop constraint ck_artifact_repository_type;
alter table artifact_repository
    add constraint ck_artifact_repository_type
    check (type in ('CI_SCREENSHOTS','CI_VIDEOS','OCI_IMAGES','NPM_PACKAGES','MAVEN_PACKAGES','DAEMON_BINARIES','DOCS','SBOMS','GO_MODULES'));

-- One file (.info, .mod or .zip) of one module version. The bytes are an ordinary blob keyed by
-- sha256. module_path and version are stored decoded (real case). go_mod_sha256 is set on a zip
-- row: the sha256 of the zip's root go.mod, compared with the .mod row's blob_id on publish.
create table go_module_file (
    repository    varchar(255)  not null,
    module_path   varchar(1024) not null,
    version       varchar(255)  not null,
    kind          varchar(8)    not null,
    blob_id       varchar(64)   not null,
    size_bytes    bigint        not null,
    created_at    timestamptz   not null,
    go_mod_sha256 varchar(64),
    accessed_at   timestamptz,
    primary key (repository, module_path, version, kind)
);

alter table go_module_file
    add constraint ck_go_module_file_kind check (kind in ('info','mod','zip'));
alter table go_module_file
    add constraint fk_go_module_file_repository foreign key (repository) references artifact_repository (name);

-- The row every publish of one version locks (SELECT ... FOR UPDATE), so the .mod and .zip of one
-- version cannot race past the check that the zip's go.mod equals the .mod.
create table go_module_version (
    repository  varchar(255)  not null,
    module_path varchar(1024) not null,
    version     varchar(255)  not null,
    created_at  timestamptz   not null,
    primary key (repository, module_path, version)
);

alter table go_module_version
    add constraint fk_go_module_version_repository foreign key (repository) references artifact_repository (name);

-- CACHE TABLE, EMPTY HERE (V1's shape decision 2): the proxy's cached @v/list and @latest. The
-- library maps it whatever this service registers, so the table must exist for the mapping to
-- validate; no GO_PROXY row can exist in this database.
create table go_proxy_document (
    repository    varchar(255)  not null,
    module_path   varchar(1024) not null,
    name          varchar(8)    not null,
    doc           text          not null,
    etag          varchar(255),
    last_modified varchar(255),
    fetched_at    timestamptz   not null,
    primary key (repository, module_path, name)
);

alter table go_proxy_document
    add constraint fk_go_proxy_document_repository foreign key (repository) references artifact_repository (name);

-- The publish-if-changed ledger takes Go too. A Go module path can be longer than a maven
-- coordinate, so package_name widens to the module_path width above.
alter table content_hash drop constraint ck_content_hash_ecosystem;
alter table content_hash
    add constraint ck_content_hash_ecosystem check (ecosystem in ('maven','npm','go'));
alter table content_hash alter column package_name type varchar(1024);
