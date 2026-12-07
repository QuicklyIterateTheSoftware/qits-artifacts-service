-- The ci-baselines blob type (qits-3013): qits-landing-app's regenerated test baselines (PNG
-- screenshots, HTML freezes, the JSON manifest, woff2 fonts), moved out of git into the blob store.
-- Stored as ordinary artifact_record rows, exactly like ci-screenshots, so no table changes.
--
-- Widened by RE-ENUMERATION, never by appending (V1's rule): the constraint is dropped by name and
-- re-added listing every key the profiles register as the tree stands, now ten with CI_BASELINES.
alter table artifact_repository drop constraint ck_artifact_repository_type;
alter table artifact_repository
    add constraint ck_artifact_repository_type
    check (type in ('CI_SCREENSHOTS','CI_VIDEOS','CI_BASELINES','OCI_IMAGES','NPM_PACKAGES','MAVEN_PACKAGES','DAEMON_BINARIES','DOCS','SBOMS','GO_MODULES'));
