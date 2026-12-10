-- Independently reviewed operational policy. Does not change the historical catalog or ledger.
CREATE FUNCTION pg_temp.hms_identity_functions()
RETURNS TABLE (signature text, declaration text, result_type text, grantee text, body text)
LANGUAGE sql STABLE SET search_path = pg_catalog, pg_temp
AS $manifest$
    VALUES
    ('check_account(text,text)', 'check_account(email text, password_hash text)', 'void', 'owner', $body$
BEGIN
    IF email IS NULL OR length(email) > 255 OR email <> lower(btrim(email))
       OR email !~ '^[^[:space:]@]+@[^[:space:]@]+$'
       OR (password_hash IS NOT NULL AND password_hash !~ '^\$2[aby]\$(0[4-9]|[12][0-9]|3[01])\$[./A-Za-z0-9]{53}$') THEN
        RAISE EXCEPTION 'Invalid identity input' USING ERRCODE = '22023';
    END IF;
END;
$body$),
    ('lock_email(text)', 'lock_email(account_email text)', 'void', 'owner', $body$
BEGIN
    -- Web registration and the separate ADMIN login share the case-insensitive lookup key.
    PERFORM pg_advisory_xact_lock(hashtextextended(upper(account_email), 273119));
END;
$body$),
    ('check_new_email(text)', 'check_new_email(account_email text)', 'void', 'owner', $body$
BEGIN
    PERFORM clinicgrid_identity.lock_email(account_email);
    IF EXISTS (SELECT 1 FROM public.users u WHERE upper(u.email) = upper(account_email)) THEN
        RAISE EXCEPTION 'Identity email is already registered' USING ERRCODE = '23505';
    END IF;
END;
$body$),
    ('lock_user(bigint,boolean)', 'lock_user(account_id bigint, exclusive_lock boolean)', 'bigint', 'runtime', $body$
DECLARE
    locked_id bigint;
BEGIN
    IF account_id IS NULL OR account_id <= 0 OR exclusive_lock IS NULL THEN
        RAISE EXCEPTION 'Invalid identity lock request' USING ERRCODE = '22023';
    END IF;
    IF exclusive_lock THEN
        SELECT u.id INTO locked_id FROM public.users u WHERE u.id = account_id FOR UPDATE;
    ELSE
        SELECT u.id INTO locked_id FROM public.users u WHERE u.id = account_id FOR SHARE;
    END IF;
    RETURN locked_id;
END;
$body$),
    ('require_admin(bigint)', 'require_admin(actor_id bigint)', 'void', 'owner', $body$
BEGIN
    PERFORM u.id FROM public.users u WHERE u.id = actor_id AND u.role = 'ADMIN' FOR SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Live administrator identity required' USING ERRCODE = '42501';
    END IF;
END;
$body$),
    ('authorize(xid8,integer,text,bytea)', 'authorize(work_xid xid8, work_pid integer, task text, scope bytea)', 'void', 'workflow', $body$
BEGIN
    IF session_user <> 'hms_identity_workflow' THEN
        RAISE EXCEPTION 'Dedicated identity workflow login required' USING ERRCODE = '42501';
    END IF;
    IF work_xid IS NULL OR work_pid IS NULL OR work_pid <= 0 OR task IS NULL
       OR task NOT IN ('register_google', 'create_doctor', 'doctor_decision', 'link_google', 'revoke_password')
       OR scope IS NULL OR octet_length(scope) <> 32 THEN
        RAISE EXCEPTION 'Invalid identity workflow authorization' USING ERRCODE = '22023';
    END IF;

    WITH expired AS (
        SELECT a.work_xid, a.work_pid FROM ONLY clinicgrid_identity.authorizations a
        WHERE a.expires_at <= clock_timestamp()
        ORDER BY a.expires_at LIMIT 64 FOR UPDATE SKIP LOCKED
    )
    DELETE FROM ONLY clinicgrid_identity.authorizations a USING expired e
    WHERE a.work_xid = e.work_xid AND a.work_pid = e.work_pid;

    INSERT INTO clinicgrid_identity.authorizations(work_xid, work_pid, task, scope, expires_at) VALUES
        (work_xid, work_pid, task, scope, clock_timestamp() + interval '30 seconds');
END;
$body$),
    ('consume(text,bigint,bigint,text,text)', 'consume(task text, actor bigint, subject bigint, first_value text, second_value text)', 'void', 'owner', $body$
BEGIN
    DELETE FROM ONLY clinicgrid_identity.authorizations a
    WHERE a.work_xid = pg_current_xact_id() AND a.work_pid = pg_backend_pid() AND a.task = consume.task
      AND a.expires_at > clock_timestamp()
      AND a.scope = sha256(convert_to(jsonb_build_array(actor, subject, first_value, second_value)::text, 'UTF8'));
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Independent authorization required for identity operation' USING ERRCODE = '42501';
    END IF;
END;
$body$),
    ('register_patient(text,text,text)', 'register_patient(account_email text, password_hash text, google_subject text)', 'bigint', 'runtime', $body$
DECLARE
    created_id bigint;
BEGIN
    PERFORM clinicgrid_identity.check_account(account_email, password_hash);
    IF (password_hash IS NULL) = (google_subject IS NULL)
       OR (google_subject IS NOT NULL AND (length(google_subject) NOT BETWEEN 1 AND 255 OR google_subject ~ '[[:space:]]')) THEN
        RAISE EXCEPTION 'Invalid patient credentials' USING ERRCODE = '22023';
    END IF;
    IF google_subject IS NOT NULL THEN
        PERFORM clinicgrid_identity.consume('register_google', NULL, NULL, account_email, google_subject);
    END IF;
    PERFORM clinicgrid_identity.check_new_email(account_email);
    INSERT INTO public.users(email, password, role, google_id)
        VALUES (account_email, password_hash, 'PATIENT', google_subject) RETURNING id INTO created_id;
    RETURN created_id;
END;
$body$),
    ('create_doctor(bigint,text,text)', 'create_doctor(actor_id bigint, account_email text, password_hash text)', 'bigint', 'runtime', $body$
DECLARE
    created_id bigint;
BEGIN
    PERFORM clinicgrid_identity.consume('create_doctor', actor_id, NULL, account_email, password_hash);
    IF actor_id IS NOT NULL THEN
        PERFORM clinicgrid_identity.require_admin(actor_id);
    END IF;
    PERFORM clinicgrid_identity.check_account(account_email, password_hash);
    IF password_hash IS NULL THEN
        RAISE EXCEPTION 'Doctor requires a password' USING ERRCODE = '22023';
    END IF;
    PERFORM clinicgrid_identity.check_new_email(account_email);
    INSERT INTO public.users(email, password, role) VALUES (account_email, password_hash, 'DOCTOR')
        RETURNING id INTO created_id;
    RETURN created_id;
END;
$body$),
    ('decide_doctor_role(bigint,bigint,bigint,text)', 'decide_doctor_role(application_id bigint, actor_id bigint, applicant_id bigint, decision text)', 'bigint', 'runtime', $body$
DECLARE
    changed_id bigint;
BEGIN
    PERFORM clinicgrid_identity.consume('doctor_decision', actor_id, application_id, decision, applicant_id::text);
    PERFORM clinicgrid_identity.require_admin(actor_id);
    IF decision IS NULL OR decision NOT IN ('approve','reject') THEN
        RAISE EXCEPTION 'Invalid doctor application decision' USING ERRCODE = '22023';
    END IF;
    UPDATE public.users u SET role = CASE decision WHEN 'approve' THEN 'DOCTOR' ELSE 'PATIENT' END
    FROM public.doctor_applications a
    WHERE a.id = application_id AND a.status = 'PENDING' AND a.user_id = applicant_id AND u.id = applicant_id
      AND ((decision = 'approve' AND u.role IN ('PATIENT', 'DOCTOR')) OR (decision = 'reject' AND u.role = 'DOCTOR'))
    RETURNING u.id INTO changed_id;
    IF changed_id IS NULL THEN
        RAISE EXCEPTION 'No eligible account for this doctor application decision' USING ERRCODE = '42501';
    END IF;
    RETURN changed_id;
END;
$body$),
    ('link_google(bigint,text,text)', 'link_google(account_id bigint, account_email text, google_subject text)', 'void', 'runtime', $body$
BEGIN
    PERFORM clinicgrid_identity.consume('link_google', NULL, account_id, account_email, google_subject);
    IF google_subject IS NULL OR length(google_subject) NOT BETWEEN 1 AND 255 OR google_subject ~ '[[:space:]]' THEN
        RAISE EXCEPTION 'Invalid Google subject' USING ERRCODE = '22023';
    END IF;
    UPDATE public.users u SET google_id = google_subject
    WHERE u.id = account_id AND lower(btrim(u.email)) = account_email
      AND u.password IS NOT NULL AND (u.google_id IS NULL OR u.google_id = google_subject);
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Account cannot be linked' USING ERRCODE = '42501';
    END IF;
END;
$body$),
    ('revoke_password(bigint)', 'revoke_password(account_id bigint)', 'void', 'runtime', $body$
BEGIN
    PERFORM clinicgrid_identity.consume('revoke_password', NULL, account_id, NULL, NULL);
    UPDATE public.users u SET password = NULL
    WHERE u.id = account_id AND u.google_id IS NOT NULL AND btrim(u.google_id) <> '';
    IF NOT FOUND THEN
        RAISE EXCEPTION 'A linked Google account is required' USING ERRCODE = '42501';
    END IF;
END;
$body$),
    ('create_admin(text,text,text)', 'create_admin(account_email text, password_hash text, existing_policy text)', 'bigint', 'provisioner', $body$
DECLARE
    created_id bigint;
    existing_count bigint;
    existing_role text;
BEGIN
    IF session_user <> 'hms_identity_provisioner' THEN
        RAISE EXCEPTION 'Dedicated administrator provisioning login required' USING ERRCODE = '42501';
    END IF;
    PERFORM clinicgrid_identity.check_account(account_email, password_hash);
    IF password_hash IS NULL OR existing_policy IS NULL OR existing_policy NOT IN ('skip','fail') THEN
        RAISE EXCEPTION 'Invalid administrator provisioning parameters' USING ERRCODE = '22023';
    END IF;
    PERFORM clinicgrid_identity.lock_email(account_email);
    SELECT count(*), min(u.role) INTO existing_count, existing_role
    FROM public.users u WHERE upper(u.email) = upper(account_email);
    IF existing_count <> 0 THEN
        IF existing_count = 1 AND existing_role = 'ADMIN' AND existing_policy = 'skip' THEN
            RETURN NULL;
        END IF;
        RAISE EXCEPTION 'Target account already exists' USING ERRCODE = '23505';
    END IF;
    INSERT INTO public.users(email, password, role) VALUES (account_email, password_hash, 'ADMIN')
        RETURNING id INTO created_id;
    RETURN created_id;
END;
$body$)
$manifest$;

CREATE FUNCTION pg_temp.hms_identity_roles(runtime_name name) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $roles$
DECLARE
    owner_name name := 'hms_identity_owner';
    workflow_name name := 'hms_identity_workflow';
    provision_name name := 'hms_identity_provisioner';
BEGIN
    IF current_user <> session_user OR current_user IN (owner_name, workflow_name, provision_name)
       OR runtime_name IN (owner_name, workflow_name, provision_name, current_user)
       OR (SELECT count(*) FROM pg_roles WHERE rolname IN (owner_name, workflow_name, provision_name)
           AND rolcanlogin = (rolname <> owner_name)
           AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls)) <> 3 THEN
        RAISE EXCEPTION 'Distinct identity owner, workflow, provisioning, runtime and migration roles are required';
    END IF;
    IF EXISTS (SELECT 1 FROM pg_auth_members m JOIN pg_roles r ON r.oid = m.member
               WHERE r.rolname IN (owner_name, workflow_name, provision_name))
       OR NOT pg_has_role(current_user, owner_name, 'SET')
       OR pg_has_role(current_user, workflow_name, 'MEMBER')
       OR pg_has_role(current_user, provision_name, 'MEMBER')
       OR pg_has_role(runtime_name, owner_name, 'MEMBER')
       OR pg_has_role(runtime_name, workflow_name, 'MEMBER')
       OR pg_has_role(runtime_name, provision_name, 'MEMBER')
       OR pg_has_role(runtime_name, current_user, 'MEMBER') THEN
        RAISE EXCEPTION 'Identity role membership violates credential separation';
    END IF;
    PERFORM pg_temp.hms_runtime_acl_preflight(workflow_name);
    PERFORM pg_temp.hms_runtime_acl_preflight(provision_name);
    IF NOT (has_database_privilege(workflow_name, current_database(), 'CONNECT')
            AND has_database_privilege(provision_name, current_database(), 'CONNECT')) THEN
        RAISE EXCEPTION 'Identity logins require CONNECT on the target database';
    END IF;
END;
$roles$;

CREATE FUNCTION pg_temp.hms_identity_acl(runtime_name name, reconcile boolean) RETURNS void
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp
AS $acl$
DECLARE
    runtime_oid oid := (SELECT oid FROM pg_roles WHERE rolname = runtime_name);
    owner_oid oid := 'hms_identity_owner'::regrole;
    workflow_oid oid := 'hms_identity_workflow'::regrole;
    provision_oid oid := 'hms_identity_provisioner'::regrole;
    users_oid oid := to_regclass('public.users');
    apps_oid oid := to_regclass('public.doctor_applications');
    sequence_oid oid := pg_get_serial_sequence('public.users', 'id')::regclass;
    authorization_oid oid;
    boundary_oid oid;
    function_oid oid;
    permitted_oid oid;
    permitted_name name;
    routine record;
    runtime_roles oid[] := ARRAY(SELECT pg_temp.hms_runtime_roles(runtime_oid));
    denied_table text := 'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN, SELECT WITH GRANT OPTION';
    denied_columns text := 'INSERT, UPDATE, REFERENCES, SELECT WITH GRANT OPTION';
BEGIN
    PERFORM pg_temp.hms_identity_roles(runtime_name);
    IF NOT EXISTS (SELECT 1 FROM pg_class WHERE oid = users_oid AND relkind = 'r'
                   AND relowner = current_user::regrole)
       OR NOT EXISTS (SELECT 1 FROM pg_class WHERE oid = apps_oid AND relkind = 'r'
                      AND relowner = current_user::regrole)
       OR EXISTS (SELECT 1 FROM pg_rewrite WHERE ev_class IN (users_oid, apps_oid))
       OR EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid IN (users_oid, apps_oid) AND NOT tgisinternal)
       OR EXISTS (SELECT 1 FROM pg_inherits
                  WHERE inhrelid IN (users_oid, apps_oid)
                     OR inhparent IN (users_oid, apps_oid))
       OR NOT EXISTS (SELECT 1 FROM pg_class WHERE oid = sequence_oid AND relkind = 'S'
                      AND relowner = current_user::regrole)
       OR NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = users_oid AND attname = 'id' AND attidentity <> '') THEN
        RAISE EXCEPTION 'Expected migration-owned users table and native identity';
    END IF;

    IF reconcile THEN
        EXECUTE format('REVOKE ALL ON public.users FROM %I RESTRICT', runtime_name);
        EXECUTE format('REVOKE ALL (email, google_id, id, password, role) ON public.users FROM %I RESTRICT', runtime_name);
        EXECUTE format('REVOKE ALL ON SEQUENCE %s FROM %I RESTRICT', sequence_oid::regclass, runtime_name);
        EXECUTE format('GRANT SELECT ON public.users TO %I', runtime_name);

        GRANT USAGE ON SCHEMA public TO hms_identity_owner;
        GRANT SELECT (email, google_id, id, password, role), INSERT (email, google_id, password, role),
              UPDATE (google_id, password, role) ON public.users TO hms_identity_owner;
        GRANT SELECT (id, status, user_id) ON public.doctor_applications TO hms_identity_owner;
        CREATE SCHEMA IF NOT EXISTS clinicgrid_identity AUTHORIZATION hms_identity_owner;
    END IF;
    SELECT n.oid INTO boundary_oid FROM pg_namespace n WHERE n.nspname = 'clinicgrid_identity' AND n.nspowner = owner_oid;
    IF boundary_oid IS NULL THEN
        RAISE EXCEPTION 'Identity namespace missing or has unexpected owner';
    END IF;

    IF reconcile THEN
        -- The migration login can install reviewed code under the non-login owner.
        SET LOCAL ROLE hms_identity_owner;
        REVOKE ALL ON SCHEMA clinicgrid_identity FROM PUBLIC;
        EXECUTE format('GRANT USAGE ON SCHEMA clinicgrid_identity TO %I, hms_identity_workflow, hms_identity_provisioner', runtime_name);
        CREATE TABLE IF NOT EXISTS clinicgrid_identity.authorizations (
            work_xid xid8 NOT NULL,
            work_pid integer NOT NULL,
            task text NOT NULL,
            scope bytea NOT NULL,
            expires_at timestamptz NOT NULL,
            PRIMARY KEY (work_xid, work_pid)
        );
        FOR routine IN SELECT * FROM pg_temp.hms_identity_functions()
        LOOP
            EXECUTE format('CREATE OR REPLACE FUNCTION clinicgrid_identity.%s RETURNS %s
                            LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS %L',
                            routine.declaration, routine.result_type, routine.body);
            EXECUTE format('REVOKE ALL ON FUNCTION clinicgrid_identity.%s FROM PUBLIC, %I, hms_identity_workflow, hms_identity_provisioner RESTRICT',
                           routine.signature, runtime_name);
            permitted_name := CASE routine.grantee
                WHEN 'runtime' THEN runtime_name
                WHEN 'workflow' THEN 'hms_identity_workflow'
                WHEN 'provisioner' THEN 'hms_identity_provisioner'
            END;
            IF permitted_name IS NOT NULL THEN
                EXECUTE format('GRANT EXECUTE ON FUNCTION clinicgrid_identity.%s TO %I',
                               routine.signature, permitted_name);
            END IF;
        END LOOP;
        RESET ROLE;
    END IF;

    IF NOT has_table_privilege(runtime_oid, users_oid, 'SELECT') OR EXISTS (
        SELECT 1 FROM unnest(runtime_roles || ARRAY[workflow_oid, provision_oid]) AS role_oid
        WHERE has_table_privilege(role_oid, users_oid, denied_table)
           OR has_any_column_privilege(role_oid, users_oid, denied_columns)
           OR has_sequence_privilege(role_oid, sequence_oid, 'USAGE, SELECT, UPDATE')
           OR (role_oid IN (workflow_oid, provision_oid)
               AND has_any_column_privilege(role_oid, users_oid, 'SELECT'))
    ) THEN
        RAISE EXCEPTION 'Forbidden effective identity table or sequence privileges';
    END IF;
    IF NOT has_schema_privilege(owner_oid, 'public', 'USAGE')
       OR has_schema_privilege(owner_oid, 'public', 'CREATE')
       OR has_schema_privilege(owner_oid, 'public', 'USAGE WITH GRANT OPTION')
       OR has_table_privilege(owner_oid, users_oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')
       OR has_table_privilege(owner_oid, apps_oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')
       OR has_any_column_privilege(owner_oid, users_oid, 'REFERENCES, SELECT WITH GRANT OPTION, INSERT WITH GRANT OPTION, UPDATE WITH GRANT OPTION')
       OR has_any_column_privilege(owner_oid, apps_oid, 'INSERT, UPDATE, REFERENCES, SELECT WITH GRANT OPTION, INSERT WITH GRANT OPTION, UPDATE WITH GRANT OPTION')
       OR has_sequence_privilege(owner_oid, sequence_oid, 'USAGE, SELECT, UPDATE')
       OR EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = users_oid AND a.attnum > 0 AND NOT a.attisdropped
           AND (has_column_privilege(owner_oid, users_oid, a.attnum, 'INSERT') <> (a.attname IN ('email','google_id','password','role'))
                OR has_column_privilege(owner_oid, users_oid, a.attnum, 'UPDATE') <> (a.attname IN ('google_id','password','role'))
                OR has_column_privilege(owner_oid, users_oid, a.attnum, 'SELECT') <> (a.attname IN ('email','google_id','id','password','role'))))
       OR EXISTS (SELECT 1 FROM pg_attribute a WHERE a.attrelid = apps_oid AND a.attnum > 0 AND NOT a.attisdropped
           AND has_column_privilege(owner_oid, apps_oid, a.attnum, 'SELECT') <> (a.attname IN ('id','status','user_id'))) THEN
        RAISE EXCEPTION 'Unexpected privileges for the identity routine owner';
    END IF;
    IF EXISTS (
        SELECT 1 FROM (VALUES (runtime_oid), (workflow_oid), (provision_oid)) AS allowed(role_oid)
        WHERE NOT has_schema_privilege(role_oid, boundary_oid, 'USAGE')
    ) OR EXISTS (
        SELECT 1 FROM pg_namespace n
        CROSS JOIN LATERAL aclexplode(coalesce(n.nspacl, acldefault('n', owner_oid))) a
        WHERE n.oid = boundary_oid AND a.grantee <> owner_oid
          AND (a.grantee NOT IN (runtime_oid, workflow_oid, provision_oid)
               OR a.privilege_type <> 'USAGE' OR a.is_grantable)
    ) THEN
        RAISE EXCEPTION 'Unexpected identity schema privileges';
    END IF;

    SELECT c.oid INTO authorization_oid FROM pg_class c
    WHERE c.relnamespace = boundary_oid AND c.relname = 'authorizations' AND c.relkind = 'r'
      AND c.relpersistence = 'p' AND c.relowner = owner_oid AND NOT c.relrowsecurity;
    IF authorization_oid IS NULL
       OR EXISTS (SELECT 1 FROM pg_rewrite WHERE ev_class = authorization_oid)
       OR EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid = authorization_oid AND NOT tgisinternal)
       OR EXISTS (SELECT 1 FROM pg_inherits WHERE inhrelid = authorization_oid OR inhparent = authorization_oid)
       OR EXISTS (
        SELECT 1 FROM pg_class c
        CROSS JOIN LATERAL aclexplode(coalesce(c.relacl, acldefault('r', owner_oid))) g
        WHERE c.oid = authorization_oid AND g.grantee <> owner_oid
    ) OR EXISTS (
        SELECT 1 FROM pg_attribute a CROSS JOIN LATERAL aclexplode(a.attacl) g
        WHERE a.attrelid = authorization_oid AND g.grantee <> owner_oid
    ) OR ARRAY(
        SELECT CASE WHEN a.attnotnull AND a.attgenerated = '' AND a.attidentity = '' AND NOT a.atthasdef
                     THEN a.attname || ':' || a.atttypid::regtype::text END
        FROM pg_attribute a WHERE a.attrelid = authorization_oid AND a.attnum > 0 AND NOT a.attisdropped
        ORDER BY a.attnum
    ) IS DISTINCT FROM ARRAY['work_xid:xid8','work_pid:integer','task:text','scope:bytea','expires_at:timestamp with time zone']
    OR (SELECT array_agg(pg_get_constraintdef(oid)) FROM pg_constraint WHERE conrelid = authorization_oid AND contype <> 'n')
        IS DISTINCT FROM ARRAY['PRIMARY KEY (work_xid, work_pid)'] THEN
        RAISE EXCEPTION 'Unexpected identity authorization storage';
    END IF;

    FOR routine IN SELECT * FROM pg_temp.hms_identity_functions()
    LOOP
        SELECT p.oid INTO function_oid FROM pg_proc p WHERE p.pronamespace = boundary_oid
          AND p.proname = split_part(routine.signature, '(', 1)
          AND oidvectortypes(p.proargtypes) = replace(split_part(split_part(routine.signature, '(', 2), ')', 1), ',', ', ');
        permitted_oid := CASE routine.grantee
            WHEN 'runtime' THEN runtime_oid WHEN 'workflow' THEN workflow_oid WHEN 'provisioner' THEN provision_oid
        END;
        IF NOT EXISTS (
            SELECT 1 FROM pg_proc p JOIN pg_language l ON l.oid = p.prolang
            WHERE p.oid = function_oid AND p.proowner = owner_oid AND p.prosecdef AND l.lanname = 'plpgsql'
              AND p.prokind = 'f' AND p.prorettype = to_regtype(routine.result_type)
              AND p.proconfig = ARRAY['search_path=pg_catalog, pg_temp'] AND p.prosrc = routine.body
              AND pg_get_function_arguments(p.oid) = split_part(split_part(routine.declaration, '(', 2), ')', 1)
              AND p.pronargdefaults = 0 AND p.provariadic = 0 AND p.prosupport = 0
              AND NOT (p.proretset OR p.proisstrict OR p.proleakproof)
              AND p.provolatile = 'v' AND p.proparallel = 'u'
              AND NOT EXISTS (
                  SELECT 1 FROM aclexplode(coalesce(p.proacl, acldefault('f', owner_oid))) g
                  WHERE g.grantee <> owner_oid
                    AND (g.grantee IS DISTINCT FROM permitted_oid OR g.privilege_type <> 'EXECUTE' OR g.is_grantable)
              )
        ) OR (permitted_oid IS NOT NULL AND NOT has_function_privilege(permitted_oid, function_oid, 'EXECUTE')) THEN
            RAISE EXCEPTION 'Unexpected identity routine definition or privileges on %', routine.signature;
        END IF;
    END LOOP;

    -- Protected logins can invoke their routine and have no application relation access.
    IF EXISTS (
        SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        CROSS JOIN unnest(ARRAY[workflow_oid, provision_oid]) AS role_oid
        WHERE c.relkind IN ('r','p','v','m','f','S')
          AND n.nspname NOT LIKE 'pg!_%' ESCAPE '!' AND n.nspname <> 'information_schema'
          AND has_schema_privilege(role_oid, n.oid, 'USAGE')
          AND CASE WHEN c.relkind = 'S' THEN has_sequence_privilege(role_oid, c.oid, 'USAGE, SELECT, UPDATE')
                   ELSE has_table_privilege(role_oid, c.oid, 'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER, MAINTAIN')
                        OR has_any_column_privilege(role_oid, c.oid, 'SELECT, INSERT, UPDATE, REFERENCES')
              END
    ) THEN
        RAISE EXCEPTION 'Identity login has application relation access beyond EXECUTE';
    END IF;

    IF (SELECT count(*) FROM pg_proc WHERE pronamespace = boundary_oid)
       <> (SELECT count(*) FROM pg_temp.hms_identity_functions())
       OR EXISTS (
           SELECT 1 FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
           CROSS JOIN unnest(runtime_roles || ARRAY[workflow_oid, provision_oid]) AS role_oid
           WHERE p.prosecdef AND n.oid <> boundary_oid
             AND n.nspname NOT LIKE 'pg!_%' ESCAPE '!' AND n.nspname <> 'information_schema'
             -- A stored view can call a function even if its schema is hidden from the caller.
             AND has_function_privilege(role_oid, p.oid, 'EXECUTE')
       ) OR EXISTS (
           SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           CROSS JOIN unnest(runtime_roles || ARRAY[workflow_oid, provision_oid]) AS role_oid
           WHERE c.relkind IN ('v','f') AND n.nspname NOT LIKE 'pg!_%' ESCAPE '!'
             AND n.nspname <> 'information_schema' AND has_schema_privilege(role_oid, n.oid, 'USAGE')
             AND (has_table_privilege(role_oid, c.oid, 'INSERT, UPDATE, DELETE')
                  OR has_any_column_privilege(role_oid, c.oid, 'INSERT, UPDATE'))
       ) OR EXISTS (
           -- Rules and triggers can execute with rights the runtime does not possess directly.
           SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
           CROSS JOIN unnest(runtime_roles) AS role_oid
           WHERE c.relkind IN ('r','p','f') AND n.nspname NOT LIKE 'pg!_%' ESCAPE '!'
             AND n.nspname <> 'information_schema' AND has_schema_privilege(role_oid, n.oid, 'USAGE')
             AND (has_table_privilege(role_oid, c.oid, 'INSERT, UPDATE, DELETE, TRUNCATE')
                  OR has_any_column_privilege(role_oid, c.oid, 'INSERT, UPDATE'))
             AND (EXISTS (SELECT 1 FROM pg_rewrite r WHERE r.ev_class = c.oid) OR EXISTS (
                 SELECT 1 FROM pg_trigger t JOIN pg_proc p ON p.oid = t.tgfoid
                 WHERE t.tgrelid = c.oid AND NOT t.tgisinternal
                   AND NOT (c.oid = 'public.appointments'::regclass
                            AND t.tgname = 'trg_appointments_immutable_offer_snapshot'
                            AND p.oid = 'public.reject_appointment_offer_snapshot_change()'::regprocedure
                            AND NOT p.prosecdef)
             ))
       ) THEN
        RAISE EXCEPTION 'Unreviewed executable definer routine or writable relation at the identity boundary';
    END IF;
END;
$acl$;
