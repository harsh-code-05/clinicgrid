-- Operational ACL policy. This is not a schema migration and does not modify the ledger.
-- These invoker functions are private to the migration connection.
CREATE FUNCTION pg_temp.hms_runtime_roles(runtime_oid oid) RETURNS SETOF oid
LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp
AS $roles$
    SELECT r.oid
    FROM pg_roles r
    WHERE r.oid = runtime_oid
       OR pg_has_role(runtime_oid, r.oid, 'USAGE')
       OR pg_has_role(runtime_oid, r.oid, 'SET')
       OR pg_has_role(runtime_oid, r.oid, 'MEMBER')
$roles$;

CREATE FUNCTION pg_temp.hms_runtime_acl_preflight(runtime_name name) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $preflight$
DECLARE
    runtime_oid oid := (SELECT oid FROM pg_roles WHERE rolname = runtime_name);
    reachable oid[] := ARRAY(SELECT pg_temp.hms_runtime_roles(runtime_oid));
    metadata_oid oid;
    metadata_name text;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = runtime_name AND rolcanlogin)
       OR EXISTS (
        SELECT 1 FROM pg_roles r WHERE r.oid = ANY (reachable)
          AND (r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls
            OR r.rolname IN ('pg_read_all_data', 'pg_write_all_data', 'pg_read_server_files',
                             'pg_write_server_files', 'pg_execute_server_program')
            OR EXISTS (SELECT 1 FROM pg_auth_members m WHERE m.member = r.oid AND m.admin_option)
            OR EXISTS (SELECT 1 FROM pg_database d WHERE d.datname = current_database()
                       AND (d.datdba = r.oid OR has_database_privilege(r.oid, d.oid, 'CREATE')))
            OR EXISTS (
                SELECT 1 FROM pg_namespace n
                WHERE n.nspname NOT LIKE 'pg!_%' ESCAPE '!' AND n.nspname <> 'information_schema'
                  AND (n.nspowner = r.oid OR has_schema_privilege(r.oid, n.oid, 'CREATE')
                       OR EXISTS (SELECT 1 FROM pg_class c WHERE c.relnamespace = n.oid AND c.relowner = r.oid)
                       OR EXISTS (SELECT 1 FROM pg_proc p WHERE p.pronamespace = n.oid AND p.proowner = r.oid)
                       OR EXISTS (SELECT 1 FROM pg_type t WHERE t.typnamespace = n.oid AND t.typowner = r.oid))
            ))
    ) THEN
        RAISE EXCEPTION 'Application runtime role % fails least-privilege attestation requirements', runtime_name;
    END IF;

    -- Do not proceed with schema changes if the runtime can already mutate or delegate access to the ledger.
    FOREACH metadata_name IN ARRAY ARRAY['hms_migration.release_target', 'hms_migration.migration_ledger']
    LOOP
        metadata_oid := to_regclass(metadata_name);
        IF metadata_oid IS NOT NULL AND EXISTS (
            SELECT 1 FROM unnest(reachable) role_oid
            WHERE has_table_privilege(role_oid, metadata_oid,
                  'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN, SELECT WITH GRANT OPTION')
               OR has_any_column_privilege(role_oid, metadata_oid, 'INSERT, UPDATE, REFERENCES, SELECT WITH GRANT OPTION')
        ) THEN
            RAISE EXCEPTION 'Forbidden effective migration metadata privileges on % for %', metadata_name, runtime_name;
        END IF;
    END LOOP;

END;
$preflight$;

CREATE FUNCTION pg_temp.hms_runtime_acl_defaults(runtime_name name, reconcile_defaults boolean) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $defaults$
DECLARE
    runtime_oid oid := (SELECT oid FROM pg_roles WHERE rolname = runtime_name);
    reachable oid[] := ARRAY(SELECT pg_temp.hms_runtime_roles(runtime_oid));
BEGIN
    IF reconcile_defaults THEN
        -- Remove only the defaults installed by the previous runner, for its own grantor.
        EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES FROM %I', runtime_name);
        EXECUTE format('ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES FROM %I', runtime_name);
    END IF;
    IF EXISTS (
        SELECT 1 FROM pg_default_acl d
        CROSS JOIN LATERAL aclexplode(d.defaclacl) grant_row
        WHERE d.defaclobjtype IN ('r', 'S')
          AND (d.defaclnamespace = 0 OR d.defaclnamespace IN (
              SELECT oid FROM pg_namespace WHERE nspname IN ('public', 'hms_migration')
          ))
          AND (grant_row.grantee = 0 OR grant_row.grantee = ANY (reachable))
    ) THEN
        RAISE EXCEPTION 'Unexpected default table or sequence privileges are reachable by %', runtime_name;
    END IF;
END;
$defaults$;

CREATE FUNCTION pg_temp.hms_runtime_acl(runtime_name name, reconcile boolean) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $policy$
DECLARE
    runtime_oid oid := (SELECT oid FROM pg_roles WHERE rolname = runtime_name);
    owner_oid oid := (SELECT oid FROM pg_roles WHERE rolname = current_user);
    reachable oid[] := ARRAY(SELECT pg_temp.hms_runtime_roles(runtime_oid));
    rule record;
    qualified_name text;
    relation_oid oid;
    identity_sequence regclass;
    expected_columns text[];
    actual_columns text[];
    privilege text;
    denied_privileges text;
    denied_columns text;
BEGIN
    IF reconcile THEN
        IF NOT has_schema_privilege(runtime_oid, 'public', 'USAGE') THEN
            EXECUTE format('GRANT USAGE ON SCHEMA public TO %I', runtime_name);
        END IF;
        EXECUTE format('GRANT USAGE ON SCHEMA hms_migration TO %I', runtime_name);
        IF NOT has_database_privilege(runtime_oid, current_database(), 'CONNECT')
           OR NOT has_database_privilege(runtime_oid, current_database(), 'TEMP') THEN
            EXECUTE format('GRANT CONNECT, TEMPORARY ON DATABASE %I TO %I', current_database(), runtime_name);
        END IF;
    END IF;
    IF NOT has_database_privilege(runtime_oid, current_database(), 'CONNECT')
       OR NOT has_database_privilege(runtime_oid, current_database(), 'TEMP')
       OR NOT has_schema_privilege(runtime_oid, 'public', 'USAGE')
       OR NOT has_schema_privilege(runtime_oid, 'hms_migration', 'USAGE') THEN
        RAISE EXCEPTION 'Required database or schema access is absent for %', runtime_name;
    END IF;

    FOR rule IN
        SELECT * FROM (VALUES
            -- Preserve existing application capabilities on explicitly listed tables outside the DBA audit scope.
            ('public', 'ai_chat_messages', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'ai_chat_sessions', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'appointment_slots', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'appointments', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'bill_items', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'bills', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'doctor_applications', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'doctor_availability', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'doctor_locations', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'doctor_verification_history', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'doctors', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'patients', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'payment_records', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'specializations', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'users', 'SELECT, INSERT, UPDATE, DELETE', 'legacy', NULL),
            ('public', 'doctor_verification_documents', 'SELECT, INSERT, UPDATE', 'catalog', NULL),
            ('public', 'audit_logs', 'SELECT', 'audit',
             'details, entity_id, entity_name, event_type, ip_address, performed_by_email, performed_by_role, timestamp'),
            ('public', 'doctor_verification_document_events', 'SELECT', 'audit',
             'actor_role, actor_user_id, correlation_id, details, doctor_id, document_id, document_kind, event_type, occurred_at, outcome'),
            ('hms_migration', 'release_target', 'SELECT', 'metadata', NULL),
            ('hms_migration', 'migration_ledger', 'SELECT', 'metadata', NULL)
        ) AS policy(schema_name, table_name, table_privileges, kind, insert_columns)
    LOOP
        qualified_name := format('%I.%I', rule.schema_name, rule.table_name);
        relation_oid := to_regclass(qualified_name);
        IF NOT EXISTS (SELECT 1 FROM pg_class WHERE oid = relation_oid
                       AND relkind = 'r' AND relowner = owner_oid) THEN
            RAISE EXCEPTION 'Missing canonical table or unexpected migration owner on %', qualified_name;
        END IF;

        IF reconcile THEN
            IF rule.kind = 'audit' THEN
                EXECUTE format('REVOKE ALL PRIVILEGES ON TABLE %s FROM %I RESTRICT', qualified_name, runtime_name);
                SELECT string_agg(quote_ident(col), ', ') INTO privilege
                FROM unnest(string_to_array(rule.insert_columns, ', ')) col;
                EXECUTE format('GRANT INSERT (%s) ON TABLE %s TO %I', privilege, qualified_name, runtime_name);
            ELSIF rule.kind = 'catalog' THEN
                EXECUTE format('REVOKE DELETE, TRUNCATE ON TABLE %s FROM %I RESTRICT', qualified_name, runtime_name);
            END IF;
            EXECUTE format('GRANT %s ON TABLE %s TO %I', rule.table_privileges, qualified_name, runtime_name);
        END IF;

        FOREACH privilege IN ARRAY string_to_array(rule.table_privileges, ', ')
        LOOP
            IF NOT has_table_privilege(runtime_oid, relation_oid, privilege) THEN
                RAISE EXCEPTION 'Required % is absent on % for %', privilege, qualified_name, runtime_name;
            END IF;
        END LOOP;

        denied_privileges := 'TRUNCATE, REFERENCES, TRIGGER, MAINTAIN, SELECT WITH GRANT OPTION, INSERT WITH GRANT OPTION, UPDATE WITH GRANT OPTION, DELETE WITH GRANT OPTION';
        denied_columns := 'REFERENCES, SELECT WITH GRANT OPTION, INSERT WITH GRANT OPTION, UPDATE WITH GRANT OPTION';
        CASE rule.kind
            WHEN 'audit' THEN
                denied_privileges := denied_privileges || ', INSERT, UPDATE, DELETE';
                denied_columns := denied_columns || ', UPDATE';
                expected_columns := string_to_array(rule.insert_columns, ', ');
                SELECT array_agg(a.attname::text ORDER BY a.attname::text COLLATE "C") INTO actual_columns
                FROM pg_attribute a
                WHERE a.attrelid = relation_oid AND a.attnum > 0 AND NOT a.attisdropped
                  AND has_column_privilege(runtime_oid, relation_oid, a.attnum, 'INSERT');
                IF actual_columns IS DISTINCT FROM expected_columns THEN
                    RAISE EXCEPTION 'Required audit INSERT columns differ on % for %', qualified_name, runtime_name;
                END IF;
            WHEN 'metadata' THEN
                denied_privileges := denied_privileges || ', INSERT, UPDATE, DELETE';
                denied_columns := denied_columns || ', INSERT, UPDATE';
            WHEN 'catalog' THEN
                denied_privileges := denied_privileges || ', DELETE';
            ELSE NULL;
        END CASE;

        IF EXISTS (
            SELECT 1 FROM unnest(reachable) role_oid
            WHERE has_table_privilege(role_oid, relation_oid, denied_privileges)
               OR has_any_column_privilege(role_oid, relation_oid, denied_columns)
               OR (rule.kind = 'audit' AND EXISTS (
                   SELECT 1 FROM pg_attribute a
                   WHERE a.attrelid = relation_oid AND a.attnum > 0 AND NOT a.attisdropped
                     AND a.attname::text <> ALL (expected_columns)
                     AND has_column_privilege(role_oid, relation_oid, a.attnum, 'INSERT')
               ))
        ) THEN
            RAISE EXCEPTION 'Forbidden effective table privileges on % for %', qualified_name, runtime_name;
        END IF;

        IF rule.kind IN ('audit', 'legacy') THEN
            identity_sequence := pg_get_serial_sequence(qualified_name, 'id');
            IF NOT EXISTS (SELECT 1 FROM pg_class WHERE oid = identity_sequence
                           AND relkind = 'S' AND relowner = owner_oid)
               OR NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = relation_oid
                              AND attname = 'id' AND attidentity <> '') THEN
                RAISE EXCEPTION 'Missing native identity sequence or unexpected migration owner on %', qualified_name;
            END IF;

            IF rule.kind = 'audit' THEN
                IF reconcile THEN
                    EXECUTE format('REVOKE ALL PRIVILEGES ON SEQUENCE %s FROM %I RESTRICT', identity_sequence, runtime_name);
                END IF;
                denied_privileges := 'USAGE, SELECT, UPDATE';
            ELSE
                IF reconcile THEN
                    EXECUTE format('GRANT USAGE, SELECT, UPDATE ON SEQUENCE %s TO %I', identity_sequence, runtime_name);
                END IF;
                FOREACH privilege IN ARRAY ARRAY['USAGE', 'SELECT', 'UPDATE']
                LOOP
                    IF NOT has_sequence_privilege(runtime_oid, identity_sequence, privilege) THEN
                        RAISE EXCEPTION 'Required compatibility sequence privilege is absent on %', identity_sequence;
                    END IF;
                END LOOP;
                denied_privileges := 'USAGE WITH GRANT OPTION, SELECT WITH GRANT OPTION, UPDATE WITH GRANT OPTION';
            END IF;
            IF EXISTS (SELECT 1 FROM unnest(reachable) role_oid
                       WHERE has_sequence_privilege(role_oid, identity_sequence, denied_privileges)) THEN
                RAISE EXCEPTION 'Forbidden effective identity sequence privileges on % for %', identity_sequence, runtime_name;
            END IF;
        END IF;
    END LOOP;
END;
$policy$;
