-- Emergency recovery script: reverts migration 10 (DISCO-03) back to attested migration 9 (BILL-01)
-- ONLY run manually after stopping v10 writers when rolling back to a v9 application binary.
-- Requires explicit target binding via psql variables: -v expected_db=<db> -v expected_oid=<oid>
\set ON_ERROR_STOP on
\if :{?expected_db}
\else
DO $$ BEGIN RAISE EXCEPTION 'recover-disco-03-to-v9.sql requires -v expected_db=<database> -v expected_oid=<oid>'; END $$;
\endif
\if :{?expected_oid}
\else
DO $$ BEGIN RAISE EXCEPTION 'recover-disco-03-to-v9.sql requires -v expected_db=<database> -v expected_oid=<oid>'; END $$;
\endif

BEGIN READ WRITE ISOLATION LEVEL READ COMMITTED;
SET LOCAL lock_timeout TO '2s';
SET LOCAL search_path TO pg_catalog, public;

SELECT pg_catalog.set_config('hms.recover_expected_db', :'expected_db', true),
       pg_catalog.set_config('hms.recover_expected_oid', :'expected_oid', true);

DO $precheck$
BEGIN
    IF NOT pg_try_advisory_xact_lock(86031920261117001::bigint) THEN
        RAISE EXCEPTION 'Another migration runner currently holds the HMS migration advisory lock';
    END IF;
    IF to_regclass('hms_migration.release_target') IS NULL
       OR to_regclass('hms_migration.migration_ledger') IS NULL
       OR to_regclass('public.doctor_applications') IS NULL THEN
        RAISE EXCEPTION 'Recovery requires hms_migration metadata tables and public.doctor_applications';
    END IF;
END;
$precheck$;

LOCK TABLE hms_migration.release_target IN ACCESS EXCLUSIVE MODE;
LOCK TABLE hms_migration.migration_ledger IN ACCESS EXCLUSIVE MODE;
LOCK TABLE public.doctor_applications IN ACCESS EXCLUSIVE MODE;

DO $validate_state$
DECLARE
    v9_digest text;
    actual_ledger text[];
    expected_ledger text[] := ARRAY[
        '1:BASELINE:a3e17c7693856d33c0573cd6a01edcd1bbb0ea90020af3771c61819ed6b84510',
        '2:SCH-02:cd16fb26728c38de4b00aa94bfc88723b785fdc32a25fd0e89012c90c00f9d4f',
        '3:DISCO-01:cafb027118cca5c3c67458052ccf490af2e55228920ff09607df4f76f0204bf7',
        '4:DISCO-02:0ee146723ac7541c62061f10fa9634477abfcaccea609bef238d8c87059068ef',
        '5:DOC-01:7e1b311c9f1737db7aafdc617b41c66e80607e458ea970b1adc3867edc959f1e',
        '6:AI-01:39aa88774be9cb208f3ff9a51d3a8c197698bc25efcce3e92317ffbc9583a690',
        '7:AI-02:ac53d13d5a1378407a44c53ff4f5b347b0faae19a69f2c44c2c4c2260fe50d91',
        '8:APPT-CANCEL-01:69f5aa65463e1b889f9645af4956787cfe0ace91d2bd18678cb3467d096a2931',
        '9:BILL-01:9d5bf76e1a5d4e00b7d4296a193a6dfd909606d39bfa6459e71529f6fd3be670',
        '10:DISCO-03:0493c404ae43ed9e1a4a7c528308a8e44db29f417f9998566ad7345742c05328'
    ];
BEGIN
    IF current_database() IS DISTINCT FROM pg_catalog.current_setting('hms.recover_expected_db', true)
       OR pg_catalog.current_setting('hms.recover_expected_oid', true) !~ '^[0-9]+$'
       OR (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database()) IS DISTINCT FROM pg_catalog.current_setting('hms.recover_expected_oid', true)::oid THEN
        RAISE EXCEPTION 'Target database identity did not match caller expected_db / expected_oid';
    END IF;
    IF (SELECT count(*) FROM hms_migration.release_target) <> 1
       OR (SELECT count(*) FROM hms_migration.release_target
        WHERE database_name = current_database()
          AND database_oid = (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database())
          AND purpose = 'DEPLOYMENT') <> 1 THEN
        RAISE EXCEPTION 'Target database identity check failed in hms_migration.release_target';
    END IF;

    SELECT array_agg(version || ':' || migration_id || ':' || sha256 ORDER BY version)
    INTO actual_ledger
    FROM hms_migration.migration_ledger;

    IF actual_ledger IS DISTINCT FROM expected_ledger THEN
        RAISE EXCEPTION 'Target ledger does not match canonical v10 manifest chain 1..10';
    END IF;

    SELECT catalog_sha256 INTO v9_digest FROM hms_migration.migration_ledger WHERE version = 9;
    IF v9_digest IS NULL OR v9_digest !~ '^[0-9a-f]{64}$' THEN
        RAISE EXCEPTION 'Recorded v9 ledger catalog_sha256 is missing or malformed';
    END IF;

    IF EXISTS (
        SELECT 1 FROM public.doctor_applications WHERE practice_lgd_district_code IS NOT NULL
    ) THEN
        RAISE EXCEPTION 'Cannot drop non-null practice_lgd_district_code rows automatically without snapshot confirmation';
    END IF;
END;
$validate_state$;

ALTER TABLE public.doctor_applications
    DROP CONSTRAINT IF EXISTS ck_doctor_applications_practice_district_code,
    DROP COLUMN IF EXISTS practice_lgd_district_code;

DELETE FROM hms_migration.migration_ledger WHERE version = 10;

CREATE OR REPLACE FUNCTION pg_temp.hms_catalog_digest() RETURNS text
LANGUAGE sql STABLE
SET search_path TO pg_catalog
AS $digest$
    WITH namespaces AS (
        SELECT oid, nspname FROM pg_namespace WHERE nspname IN ('public', 'hms_migration')
    ), relation_catalog AS (
        SELECT c.*, n.nspname FROM pg_class c JOIN namespaces n ON n.oid = c.relnamespace
    ), definitions AS (
        SELECT nspname, relname, 'relation' AS kind, '' AS name,
               jsonb_build_array(relkind, relpersistence, relreplident, relrowsecurity, relforcerowsecurity,
                   relispartition, reloptions, pg_get_partkeydef(oid),
                   CASE WHEN relkind IN ('m', 'v') THEN pg_get_viewdef(oid) END)
        FROM relation_catalog
        UNION ALL
        SELECT c.nspname, c.relname, 'column', a.attname,
               jsonb_build_array(a.attnum, format_type(a.atttypid, a.atttypmod), a.attnotnull,
                   a.attidentity, a.attgenerated, a.attcollation, pg_get_expr(d.adbin, d.adrelid))
        FROM relation_catalog c JOIN pg_attribute a ON a.attrelid = c.oid
        LEFT JOIN pg_attrdef d ON d.adrelid = c.oid AND d.adnum = a.attnum
        WHERE a.attnum > 0 AND NOT a.attisdropped
        UNION ALL
        SELECT c.nspname, c.relname, 'constraint', con.conname,
               jsonb_build_array(pg_get_constraintdef(con.oid), con.convalidated, con.conenforced)
        FROM relation_catalog c JOIN pg_constraint con ON con.conrelid = c.oid
        UNION ALL
        SELECT c.nspname, c.relname, 'index', ic.relname,
               jsonb_build_array(pg_get_indexdef(i.indexrelid), i.indisvalid, i.indisready)
        FROM relation_catalog c JOIN pg_index i ON i.indrelid = c.oid
        JOIN pg_class ic ON ic.oid = i.indexrelid
        UNION ALL
        SELECT c.nspname, c.relname, 'trigger', t.tgname,
               jsonb_build_array(pg_get_triggerdef(t.oid), t.tgenabled)
        FROM relation_catalog c JOIN pg_trigger t ON t.tgrelid = c.oid WHERE NOT t.tgisinternal
        UNION ALL
        SELECT c.nspname, c.relname, 'sequence', '',
               jsonb_build_array(format_type(s.seqtypid, NULL), s.seqstart, s.seqincrement,
                   s.seqmax, s.seqmin, s.seqcache, s.seqcycle)
        FROM relation_catalog c JOIN pg_sequence s ON s.seqrelid = c.oid
        UNION ALL
        SELECT n.nspname, '', 'routine', p.proname || '(' || pg_get_function_identity_arguments(p.oid) || ')',
               to_jsonb(CASE WHEN p.prokind <> 'a' THEN pg_get_functiondef(p.oid) ELSE p.prosrc END)
        FROM namespaces n JOIN pg_proc p ON p.pronamespace = n.oid
        UNION ALL
        SELECT n.nspname, '', 'type', t.typname, jsonb_build_array(t.typtype, t.typnotnull,
            format_type(t.typbasetype, t.typtypmod), t.typdefault, ARRAY(
                SELECT e.enumlabel FROM pg_enum e WHERE e.enumtypid = t.oid ORDER BY e.enumsortorder))
        FROM namespaces n JOIN pg_type t ON t.typnamespace = n.oid
        WHERE t.typrelid = 0
        UNION ALL
        SELECT c.nspname, c.relname, 'policy', p.polname, jsonb_build_array(
            p.polcmd, p.polpermissive, p.polroles, pg_get_expr(p.polqual, p.polrelid), pg_get_expr(p.polwithcheck, p.polrelid))
        FROM relation_catalog c JOIN pg_policy p ON p.polrelid = c.oid
        UNION ALL
        SELECT n.nspname, '', 'extension', e.extname, to_jsonb(e.extversion)
        FROM namespaces n JOIN pg_extension e ON e.extnamespace = n.oid
    )
    SELECT encode(sha256(convert_to(
        coalesce(jsonb_agg(to_jsonb(d) ORDER BY nspname, relname, kind, name)::text, '[]'), 'UTF8')), 'hex')
    FROM definitions d
$digest$;

DO $verify_v9$
DECLARE
    v9_digest text;
    actual_digest text;
BEGIN
    SELECT catalog_sha256 INTO v9_digest FROM hms_migration.migration_ledger WHERE version = 9;
    actual_digest := pg_temp.hms_catalog_digest();

    IF v9_digest IS DISTINCT FROM actual_digest THEN
        RAISE EXCEPTION 'Recovered v9 catalog digest (%) does not match v9 ledger digest (%)', actual_digest, v9_digest;
    END IF;
END;
$verify_v9$;

COMMIT;
