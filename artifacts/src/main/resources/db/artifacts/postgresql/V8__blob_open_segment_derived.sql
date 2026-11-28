-- The blob store's open segment is derived from blob_chunk's partitions, and blob_segment goes
-- (qits-2791). On 2026-11-28 a truncate of qits_mirror's cache took that table's one row, and every
-- store there failed for about 1.5 h (qits-2788, qits-2789). This database has the same table, so it
-- has the same exposure. With no row, a cache truncate has nothing to take.
--
-- COPIED VERBATIM from qits-registries-javalib's
-- blobstore/src/main/resources/db/blobstore-derived-open-segment-upgrade.sql, the library's
-- instruction for a consumer that ran the qits-2248 upgrade, as V7 did. Keep the text identical.
-- It ships after the bump to qits-blobstore 2026.1128.211635 went live (qits-artifacts-service
-- 2026.1128.220134): older libraries read the row, so the drop must not run under one.
--
-- Everything below this line is the library's file, header included.

-- Upgrade: the open segment derived from the partitions, and the blob_segment table gone
-- (qits-2791). PostgreSQL only.
--
-- COPY THIS FILE VERBATIM INTO A MIGRATION OF YOUR OWN, after the one that ran the qits-2248 text of
-- db/blobstore-segments-upgrade.sql (or created the qits-2248 db/blobstore-tables.sql), i.e. on a
-- database that has a blob_segment table. It ends in the shape of the current db/blobstore-tables.sql.
--
-- WHY. The open segment was the single row of blob_segment, and a row is something a truncate can
-- take: on 2026-11-28 a cache truncate emptied it and every chunk insert failed for about 1.5 h
-- (qits-2789). The row only repeated what the catalog already holds. A roll always attaches open + 1,
-- and compaction never drops the segment that was open when it started or any later one, so the open
-- segment is always the highest list bound among blob_chunk's attached partitions.
--
-- RELEASE ORDER: AFTER THE LIBRARY. Ship this only once every running instance carries a library
-- from qits-2791 on, i.e. after the bump that brought it is live. Older libraries read the row in
-- their own insert, so dropping it under them fails every store. A qits-2791 library needs nothing
-- from the row (it names the derived segment in its own statements, and while the table exists its
-- roll still moves the row for the older instance beside it), so it runs the same before and after.
--
-- WHAT IT COSTS. Catalog updates only. The function is replaced in place: blob_chunk.segment's
-- default refers to it by oid, so nothing that names it changes.

-- What blob_chunk.segment defaults to, read when the row is inserted, as in db/blobstore-tables.sql —
-- see the reasoning there.
create or replace function blob_open_segment() returns integer language sql volatile as $$
    select max(substring(pg_get_expr(c.relpartbound, c.oid) from 'FOR VALUES IN \((-?\d+)\)')::integer)
    from pg_inherits i join pg_class c on c.oid = i.inhrelid
    where i.inhparent = to_regclass('blob_chunk')
$$;

drop table blob_segment;
