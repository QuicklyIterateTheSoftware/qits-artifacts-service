-- The SBOM store takes Go documents (qits-3164): the Go release postlude submits one per published
-- module with `qits artifacts publish sbom submit --type go`. Widened by RE-ENUMERATION (V1's rule):
-- the constraint is dropped by name and re-added with every type.
alter table sbom_document drop constraint ck_sbom_document_package_type;
alter table sbom_document
    add constraint ck_sbom_document_package_type
    check (package_type in ('npm','maven','docker','daemon','go'));
