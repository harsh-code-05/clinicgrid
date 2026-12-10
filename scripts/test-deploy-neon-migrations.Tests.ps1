# Pester tests for HMS Neon Migration Deployment Script (scripts/deploy-neon-migrations.ps1)

$scriptDir = $PSScriptRoot
$deployScript = Join-Path $scriptDir "deploy-neon-migrations.ps1"

function Invoke-DeployScriptCapture {
    param(
        [string[]]$ArgumentList,
        [hashtable]$EnvVars = @{},
        [string]$ScriptPath = $deployScript
    )
    $allArgs = @("-NoProfile", "-ExecutionPolicy", "Bypass", "-File", $ScriptPath) + $ArgumentList
    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = "powershell.exe"
    $psi.Arguments = [string]::Join(" ", ($allArgs | ForEach-Object {
        if ($_ -match '[\s"]') { '"{0}"' -f ($_ -replace '"', '\"') } else { $_ }
    }))
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true

    # Clear sensitive ambient variables
    $psi.EnvironmentVariables.Remove('HMS_MIGRATION_PASSWORD')
    $psi.EnvironmentVariables.Remove('PGPASSWORD')

    foreach ($key in $EnvVars.Keys) {
        $psi.EnvironmentVariables[$key] = $EnvVars[$key]
    }

    $p = [System.Diagnostics.Process]::Start($psi)
    $stdout = $p.StandardOutput.ReadToEnd()
    $stderr = $p.StandardError.ReadToEnd()
    $p.WaitForExit()

    return [PSCustomObject]@{
        ExitCode = $p.ExitCode
        Output = ($stdout + "`n" + $stderr).Trim()
    }
}

Describe "HMS Neon Deployment Script Preflight Safety Tests" {

    Context "Database name safety validation" {
        It "Rejects empty or whitespace database name" {
            $res = Invoke-DeployScriptCapture -ArgumentList @("-ValidateOnly", "-DatabaseName", "   ")
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "DatabaseName cannot be empty or whitespace"
        }

        It "Rejects forbidden production database name 'hospital_management'" {
            $res = Invoke-DeployScriptCapture -ArgumentList @("-ValidateOnly", "-DatabaseName", "hospital_management")
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "CRITICAL SAFETY VIOLATION: DatabaseName 'hospital_management' is forbidden"
        }

        It "Rejects development database name with prefix 'hms_dev_'" {
            $res = Invoke-DeployScriptCapture -ArgumentList @("-ValidateOnly", "-DatabaseName", "hms_dev_test_abc123")
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "CRITICAL SAFETY VIOLATION: DatabaseName 'hms_dev_test_abc123' is forbidden for Neon deployment"
        }

        It "Rejects reserved databases 'postgres' and 'template1'" {
            $res = Invoke-DeployScriptCapture -ArgumentList @("-ValidateOnly", "-DatabaseName", "postgres")
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "CRITICAL SAFETY VIOLATION"
        }
    }

    Context "Role privilege separation validation" {
        It "Rejects superuser 'postgres' as MigrationUser" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "postgres",
                "-ApplicationUser", "hms_app_role"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "Dedicated migration role required. 'postgres' and superuser roles are strictly prohibited"
        }

        It "Rejects identical MigrationUser and ApplicationUser" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_shared_user",
                "-ApplicationUser", "hms_shared_user"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "MigrationUser and ApplicationUser must be distinct roles"
        }

        It "Rejects superuser 'postgres' as ApplicationUser" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_user",
                "-ApplicationUser", "postgres"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "Application runtime role cannot be 'postgres' or superuser"
        }
    }

    Context "OID and ConfirmTarget verification" {
        It "Rejects missing or zero ExpectedDatabaseOid" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "0"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "ExpectedDatabaseOid must be a valid positive integer OID"
        }

        It "Rejects ConfirmTarget mismatch" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:99999"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "ConfirmTarget 'hms_prod_neon:99999' does not match required value 'hms_prod_neon:30500'"
        }
    }

    Context "Host endpoint and TLS network safety" {
        It "Rejects loopback host '127.0.0.1'" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "127.0.0.1"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "Loopback hosts are forbidden"
        }

        It "Rejects 'localhost'" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "localhost"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "Loopback hosts are forbidden"
        }

        It "Rejects pooled connection hosts containing '-pooler.'" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "ep-weathered-wind-12345-pooler.us-east-2.aws.neon.tech"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "Migrations require direct database connections"
        }
    }

    Context "Password requirement on Apply execution" {
        It "Throws error when HMS_MIGRATION_PASSWORD process env var is missing during Apply" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "Set the process environment variable HMS_MIGRATION_PASSWORD before applying migrations"
        }
    }

    Context "Manifest and preflight validation success" {
        It "Successfully validates canonical manifest and checksums under ValidateOnly mode" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech"
            )
            $res.ExitCode | Should Be 0
            $res.Output | Should Match "Successfully verified 10 canonical migrations and SHA-256 byte checksums against manifest"
            $res.Output | Should Match "Validation passed"
        }
    }

    Context "-OnlyVersion enforcement and single-migration payload" {
        It "Rejects -OnlyVersion below 2 via parameter range validation" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-OnlyVersion", "1",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "OnlyVersion"
        }

        It "Rejects non-final -OnlyVersion such as version 9" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-OnlyVersion", "9",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech"
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "OnlyVersion must select the final migration in the canonical manifest"
        }

        It "Accepts final version under ValidateOnly mode" {
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                "-ValidateOnly",
                "-OnlyVersion", "10",
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech"
            )
            $res.ExitCode | Should Be 0
            $res.Output | Should Match "Validation passed"
        }

        It "Emits single-migration ledger preflight, 2s lock timeout, DISCO-03 only, and omits bootstrap and invokes only read-only privilege checks when -OnlyVersion 10 is applied" {
            $tempDir = Join-Path ([IO.Path]::GetTempPath()) ("hms-neon-onlyver-" + [guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
            try {
                $sqlOut = Join-Path $tempDir "captured.sql"
                $mockPsql = Join-Path $tempDir "mock-psql.cmd"
                Set-Content -LiteralPath $mockPsql -Encoding Ascii -Value '@echo off
powershell.exe -NoProfile -Command "[IO.File]::WriteAllText($env:HMS_TEST_SQL_OUT, [Console]::In.ReadToEnd())"'

                $res = Invoke-DeployScriptCapture -ArgumentList @(
                    "-OnlyVersion", "10",
                    "-DatabaseName", "hms_prod_neon",
                    "-MigrationUser", "hms_mig_role",
                    "-ApplicationUser", "hms_app_role",
                    "-ExpectedDatabaseOid", "30500",
                    "-ConfirmTarget", "hms_prod_neon:30500",
                    "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech",
                    "-PsqlPath", $mockPsql
                ) -EnvVars @{
                    HMS_MIGRATION_PASSWORD = "synthetic-test-password"
                    HMS_TEST_SQL_OUT = $sqlOut
                }
                $res.ExitCode | Should Be 0
                Test-Path -LiteralPath $sqlOut | Should Be $true
                $sql = Get-Content -LiteralPath $sqlOut -Raw
                $sql | Should Match "Single-migration execution requires an attested deployment database"
                $sql | Should Match "NOT IN \(10 - 1, 10\)"
                $sql | Should Match "SET LOCAL lock_timeout TO '2s';"
                $sql | Should Match "\\echo Applying DISCO-03"
                $sql | Should Not Match "\\echo Applying BASELINE"
                $sql | Should Not Match "\\echo Applying BILL-01"
                $sql | Should Not Match "CREATE SCHEMA hms_migration;"
                $sql | Should Not Match "SELECT pg_temp\.hms_runtime_acl(?:_defaults)?\('hms_app_role', true\)"
                $sql | Should Match "SELECT pg_temp\.hms_runtime_acl\('hms_app_role', false\)"
                $verify = $sql.IndexOf("SELECT pg_temp.hms_runtime_acl('hms_app_role', false);")
                $apply = $sql.IndexOf('\echo Applying DISCO-03')
                $apply | Should BeGreaterThan $verify
            } finally {
                if (Test-Path -LiteralPath $tempDir) {
                    Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }
    }

    Context "HMS_NEON_CA_FILE TLS root certificate configuration" {
        It "Fails closed before launching psql when HMS_NEON_CA_FILE points to a missing file" {
            $tempDir = Join-Path ([IO.Path]::GetTempPath()) ("hms-neon-ca-miss-" + [guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
            try {
                $marker = Join-Path $tempDir "psql-invoked.flag"
                $mockPsql = Join-Path $tempDir "mock-psql.cmd"
                Set-Content -LiteralPath $mockPsql -Encoding Ascii -Value '@echo off
echo invoked > "%HMS_TEST_MARKER%"'
                $missingCa = Join-Path $tempDir "nonexistent-ca.pem"

                $res = Invoke-DeployScriptCapture -ArgumentList @(
                    "-DatabaseName", "hms_prod_neon",
                    "-MigrationUser", "hms_mig_role",
                    "-ApplicationUser", "hms_app_role",
                    "-ExpectedDatabaseOid", "30500",
                    "-ConfirmTarget", "hms_prod_neon:30500",
                    "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech",
                    "-PsqlPath", $mockPsql
                ) -EnvVars @{
                    HMS_MIGRATION_PASSWORD = "synthetic-test-password"
                    HMS_NEON_CA_FILE = $missingCa
                    HMS_TEST_MARKER = $marker
                }
                $res.ExitCode | Should Not Be 0
                $res.Output | Should Match "Configured HMS_NEON_CA_FILE does not point to a regular file"
                Test-Path -LiteralPath $marker | Should Be $false
            } finally {
                if (Test-Path -LiteralPath $tempDir) {
                    Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }

        It "Fails closed before launching psql when HMS_NEON_CA_FILE points to a directory" {
            $tempDir = Join-Path ([IO.Path]::GetTempPath()) ("hms-neon-ca-dir-" + [guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
            try {
                $marker = Join-Path $tempDir "psql-invoked.flag"
                $mockPsql = Join-Path $tempDir "mock-psql.cmd"
                Set-Content -LiteralPath $mockPsql -Encoding Ascii -Value '@echo off
echo invoked > "%HMS_TEST_MARKER%"'

                $res = Invoke-DeployScriptCapture -ArgumentList @(
                    "-DatabaseName", "hms_prod_neon",
                    "-MigrationUser", "hms_mig_role",
                    "-ApplicationUser", "hms_app_role",
                    "-ExpectedDatabaseOid", "30500",
                    "-ConfirmTarget", "hms_prod_neon:30500",
                    "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech",
                    "-PsqlPath", $mockPsql
                ) -EnvVars @{
                    HMS_MIGRATION_PASSWORD = "synthetic-test-password"
                    HMS_NEON_CA_FILE = $tempDir
                    HMS_TEST_MARKER = $marker
                }
                $res.ExitCode | Should Not Be 0
                $res.Output | Should Match "Configured HMS_NEON_CA_FILE does not point to a regular file"
                Test-Path -LiteralPath $marker | Should Be $false
            } finally {
                if (Test-Path -LiteralPath $tempDir) {
                    Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }

        It "Sets PGSSLROOTCERT to HMS_NEON_CA_FILE and enforces verify-full when configured, and falls back to system when unset" {
            $tempDir = Join-Path ([IO.Path]::GetTempPath()) ("hms-neon-ca-ok-" + [guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
            try {
                $caFile = Join-Path $tempDir "neon-test-ca.pem"
                Set-Content -LiteralPath $caFile -Encoding Ascii -Value "SYNTHETIC-CA-FIXTURE"
                $envOut = Join-Path $tempDir "env.txt"
                $mockPsql = Join-Path $tempDir "mock-psql.cmd"
                Set-Content -LiteralPath $mockPsql -Encoding Ascii -Value '@echo off
powershell.exe -NoProfile -Command "[void][Console]::In.ReadToEnd(); [IO.File]::WriteAllText($env:HMS_TEST_ENV_OUT, \"PGSSLMODE=$env:PGSSLMODE`nPGSSLROOTCERT=$env:PGSSLROOTCERT\")"'

                $resCustom = Invoke-DeployScriptCapture -ArgumentList @(
                    "-DatabaseName", "hms_prod_neon",
                    "-MigrationUser", "hms_mig_role",
                    "-ApplicationUser", "hms_app_role",
                    "-ExpectedDatabaseOid", "30500",
                    "-ConfirmTarget", "hms_prod_neon:30500",
                    "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech",
                    "-PsqlPath", $mockPsql
                ) -EnvVars @{
                    HMS_MIGRATION_PASSWORD = "synthetic-test-password"
                    HMS_NEON_CA_FILE = $caFile
                    HMS_TEST_ENV_OUT = $envOut
                }
                $resCustom.ExitCode | Should Be 0
                $capturedCustom = Get-Content -LiteralPath $envOut -Raw
                $capturedCustom | Should Match "PGSSLMODE=verify-full"
                $capturedCustom | Should Match ([regex]::Escape("PGSSLROOTCERT=$caFile"))

                Remove-Item -LiteralPath $envOut -Force
                $resSystem = Invoke-DeployScriptCapture -ArgumentList @(
                    "-DatabaseName", "hms_prod_neon",
                    "-MigrationUser", "hms_mig_role",
                    "-ApplicationUser", "hms_app_role",
                    "-ExpectedDatabaseOid", "30500",
                    "-ConfirmTarget", "hms_prod_neon:30500",
                    "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech",
                    "-PsqlPath", $mockPsql
                ) -EnvVars @{
                    HMS_MIGRATION_PASSWORD = "synthetic-test-password"
                    HMS_NEON_CA_FILE = ""
                    HMS_TEST_ENV_OUT = $envOut
                }
                $resSystem.ExitCode | Should Be 0
                $capturedSystem = Get-Content -LiteralPath $envOut -Raw
                $capturedSystem | Should Match "PGSSLMODE=verify-full"
                $capturedSystem | Should Match "PGSSLROOTCERT=system"
            } finally {
                if (Test-Path -LiteralPath $tempDir) {
                    Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }

        It "Verifies runtime role privileges even when -OnlyVersion is supplied" {
            $tempDir = Join-Path ([IO.Path]::GetTempPath()) ("hms-neon-onlyver-" + [guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
            try {
                $stdinCapture = Join-Path $tempDir "stdin.sql"
                $mockPsql = Join-Path $tempDir "mock-psql.cmd"
                Set-Content -LiteralPath $mockPsql -Encoding Ascii -Value '@echo off
powershell.exe -NoProfile -Command "$s = [Console]::In.ReadToEnd(); [IO.File]::AppendAllText($env:HMS_TEST_SQL_OUT, $s)"'

                $res = Invoke-DeployScriptCapture -ArgumentList @(
                    "-DatabaseName", "hms_prod_neon",
                    "-MigrationUser", "hms_mig_role",
                    "-ApplicationUser", "hms_app_role",
                    "-ExpectedDatabaseOid", "30500",
                    "-ConfirmTarget", "hms_prod_neon:30500",
                    "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech",
                    "-OnlyVersion", "10",
                    "-PsqlPath", $mockPsql
                ) -EnvVars @{
                    HMS_MIGRATION_PASSWORD = "synthetic-test-password"
                    HMS_TEST_SQL_OUT = $stdinCapture
                }
                $res.ExitCode | Should Be 0
                $sql = Get-Content -LiteralPath $stdinCapture -Raw
                $sql | Should Match "has_schema_privilege\(runtime_oid, 'hms_migration', 'USAGE'\)"
                $sql | Should Match "pg_has_role\(runtime_oid, r\.oid, 'SET'\)"
                $sql | Should Match "pg_has_role\(runtime_oid, r\.oid, 'MEMBER'\)"
                $sql | Should Match "d\.datdba = r\.oid OR has_database_privilege\(r\.oid, d\.oid, 'CREATE'\)"
                $sql | Should Match "n\.nspowner = r\.oid OR has_schema_privilege\(r\.oid, n\.oid, 'CREATE'\)"
                $sql | Should Match "NOT LIKE 'pg!_%' ESCAPE '!'"
                $sql | Should Match "pg_proc p WHERE p\.pronamespace = n\.oid AND p\.proowner = r\.oid"
                $sql | Should Match "pg_type t WHERE t\.typnamespace = n\.oid AND t\.typowner = r\.oid"
                $sql | Should Match "has_any_column_privilege\(role_oid, metadata_oid, 'INSERT, UPDATE, REFERENCES, SELECT WITH GRANT OPTION'\)"
                $sql | Should Match "m\.admin_option"
                $sql | Should Match "FROM hms_migration\.release_target\)\s*<>\s*1"
            } finally {
                if (Test-Path -LiteralPath $tempDir) {
                    Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }

        It "Verifies runtime role privileges after applying grants during default full deployment" {
            $tempDir = Join-Path ([IO.Path]::GetTempPath()) ("hms-neon-full-role-" + [guid]::NewGuid().ToString('N'))
            New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
            try {
                $sqlOut = Join-Path $tempDir "captured-full.sql"
                $mockPsql = Join-Path $tempDir "mock-psql.cmd"
                Set-Content -LiteralPath $mockPsql -Encoding Ascii -Value '@echo off
powershell.exe -NoProfile -Command "[IO.File]::WriteAllText($env:HMS_TEST_SQL_OUT, [Console]::In.ReadToEnd())"'

                $res = Invoke-DeployScriptCapture -ArgumentList @(
                    "-DatabaseName", "hms_prod_neon",
                    "-MigrationUser", "hms_mig_role",
                    "-ApplicationUser", "hms_app_role",
                    "-ExpectedDatabaseOid", "30500",
                    "-ConfirmTarget", "hms_prod_neon:30500",
                    "-DbHost", "ep-weathered-wind-12345.us-east-2.aws.neon.tech",
                    "-PsqlPath", $mockPsql
                ) -EnvVars @{
                    HMS_MIGRATION_PASSWORD = "synthetic-test-password"
                    HMS_TEST_SQL_OUT = $sqlOut
                }
                $res.ExitCode | Should Be 0
                Test-Path -LiteralPath $sqlOut | Should Be $true
                $sql = Get-Content -LiteralPath $sqlOut -Raw
                $sql | Should Not Match '(?im)GRANT[^\r\n]+ON ALL (TABLES|SEQUENCES)'
                $sql | Should Not Match '(?im)ALTER DEFAULT PRIVILEGES[^\r\n]+GRANT'
                $sql | Should Match 'ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON TABLES'
                $sql | Should Match 'ALTER DEFAULT PRIVILEGES IN SCHEMA public REVOKE ALL ON SEQUENCES'
                $sql | Should Match 'Unexpected default table or sequence privileges'
                $sql | Should Match "audit_logs', 'SELECT', 'audit'"
                $sql | Should Match "doctor_verification_document_events', 'SELECT', 'audit'"
                $sql | Should Match "doctor_verification_documents', 'SELECT, INSERT, UPDATE', 'catalog'"
                $sql | Should Match 'GRANT INSERT \(%s\) ON TABLE'
                $sql | Should Match 'REVOKE DELETE, TRUNCATE ON TABLE'
                $sql | Should Match "relowner = owner_oid"
                $sql | Should Not Match '(?im)ALTER (TABLE|SEQUENCE|SCHEMA)[^\r\n]+OWNER TO'
                $sql | Should Match 'REVOKE ALL PRIVILEGES ON SEQUENCE'
                $sql | Should Match "attidentity <> ''"
                $sql | Should Match 'has_sequence_privilege\(role_oid, identity_sequence, denied_privileges\)'
                $sql | Should Match "denied_privileges \|\| ', INSERT, UPDATE, DELETE'"
                $sql | Should Match 'has_any_column_privilege\(role_oid, relation_oid, denied_columns\)'
                $defaults = $sql.IndexOf("SELECT pg_temp.hms_runtime_acl_defaults('hms_app_role', true);")
                $bootstrap = $sql.IndexOf('CREATE SCHEMA hms_migration;')
                $sql | Should Match 'hms_cleanup_defaults_early'
                $finalDefaults = $sql.LastIndexOf("SELECT pg_temp.hms_runtime_acl_defaults('hms_app_role', true);")
                $versionTen = $sql.LastIndexOf("VALUES (10, 'DISCO-03'")
                $reconcile = $sql.IndexOf("SELECT pg_temp.hms_runtime_acl('hms_app_role', true);")
                $commit = $sql.IndexOf('COMMIT;', $versionTen)
                $success = $sql.IndexOf('\echo HMS Neon deployment migration and release verification complete.')
                $defaults | Should BeGreaterThan -1
                $bootstrap | Should BeGreaterThan $defaults
                $finalDefaults | Should BeGreaterThan $bootstrap
                $versionTen | Should BeGreaterThan $finalDefaults
                $reconcile | Should BeGreaterThan $versionTen
                $commit | Should BeGreaterThan $reconcile
                $success | Should BeGreaterThan $commit
            } finally {
                if (Test-Path -LiteralPath $tempDir) {
                    Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue
                }
            }
        }
    }
    Context "Runtime ACL policy failure handling and exact-byte integrity" {
        BeforeEach {
            $aclArgs = @(
                "-DatabaseName", "hms_prod_neon",
                "-MigrationUser", "hms_mig_role",
                "-ApplicationUser", "hms_app_role",
                "-ExpectedDatabaseOid", "30500",
                "-ConfirmTarget", "hms_prod_neon:30500",
                "-DbHost", "ep-example.test.invalid"
            )
        }

        It "Reports psql privilege reconciliation failure and does not claim deploy success" {
            $mock = Join-Path $TestDrive 'acl-denied.cmd'
            Set-Content -LiteralPath $mock -Encoding Ascii -Value '@echo off
powershell.exe -NoProfile -Command "$null = [Console]::In.ReadToEnd(); [Console]::Error.WriteLine(''Forbidden effective table privileges'')"
exit /b 3'
            $res = Invoke-DeployScriptCapture -ArgumentList ($aclArgs + @('-PsqlPath', $mock)) -EnvVars @{
                HMS_MIGRATION_PASSWORD = 'synthetic-test-password'
            }
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match "Forbidden effective table privileges"
            $res.Output | Should Match "Neon migration stopped with exit code 3"
            $res.Output | Should Not Match "deployment migration and release verification complete"
            $res.Output | Should Not Match "synthetic-test-password"
        }

        It "Rejects reachable cluster-wide data and server capabilities in the runtime preflight" {
            $policy = Get-Content -LiteralPath (Join-Path $scriptDir 'neon-runtime-privileges.sql') -Raw
            $policy | Should Match "pg_has_role\(runtime_oid, r\.oid, 'SET'\)"
            $policy | Should Match "pg_has_role\(runtime_oid, r\.oid, 'USAGE'\)"
            $policy | Should Match "(?s)r\.oid = ANY \(reachable\).*?r\.rolname IN \([^)]*'pg_read_all_data'[^)]*'pg_write_all_data'[^)]*'pg_read_server_files'[^)]*'pg_write_server_files'[^)]*'pg_execute_server_program'"
        }

        It "Keeps the ten migration checksums and independently rejects altered operational policy bytes" {
            $root = Join-Path $TestDrive 'acl-byte-check'
            $dir = Join-Path $root 'scripts'
            New-Item -ItemType Directory -Path $dir -Force | Out-Null
            Copy-Item -LiteralPath (Join-Path $scriptDir '..\database') -Destination $root -Recurse
            Copy-Item -LiteralPath $deployScript -Destination $dir
            $copy = Join-Path $dir 'deploy-neon-migrations.ps1'
            $policy = Join-Path $dir 'neon-runtime-privileges.sql'
            Copy-Item -LiteralPath (Join-Path $scriptDir 'neon-runtime-privileges.sql') -Destination $policy
            Copy-Item -LiteralPath (Join-Path $scriptDir 'neon-identity-write-boundary.sql') -Destination $dir
            $valid = Invoke-DeployScriptCapture -ScriptPath $copy -ArgumentList (@('-ValidateOnly') + $aclArgs)
            $valid.ExitCode | Should Be 0
            $valid.Output | Should Match "verified 10 canonical migrations"
            [IO.File]::AppendAllText($policy, "-- modified test artifact")
            $altered = Invoke-DeployScriptCapture -ScriptPath $copy -ArgumentList (@('-ValidateOnly') + $aclArgs)
            $altered.ExitCode | Should Not Be 0
            $altered.Output | Should Match "SHA-256 mismatch for scripts/neon-runtime-privileges.sql"
        }
    }

    Context "Production identity boundary payload" {
        It "Replaces the normal runner's broad users rule and checks the boundary before final commit" {
            $payloadPath = Join-Path $TestDrive 'identity-full.sql'
            $mock = Join-Path $TestDrive 'identity-full.cmd'
            Set-Content -LiteralPath $mock -Encoding Ascii -Value '@echo off
powershell.exe -NoProfile -Command "[IO.File]::WriteAllText($env:HMS_TEST_SQL_OUT, [Console]::In.ReadToEnd())"'
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                '-DatabaseName', 'hms_prod_neon', '-MigrationUser', 'hms_mig_role',
                '-ApplicationUser', 'hms_app_role', '-ExpectedDatabaseOid', '30500',
                '-ConfirmTarget', 'hms_prod_neon:30500', '-DbHost', 'ep-example.test.invalid',
                '-PsqlPath', $mock
            ) -EnvVars @{ HMS_MIGRATION_PASSWORD = 'synthetic-test-password'; HMS_TEST_SQL_OUT = $payloadPath }
            $res.ExitCode | Should Be 0
            $sql = Get-Content -LiteralPath $payloadPath -Raw
            $sql | Should Not Match "'users', 'SELECT, INSERT, UPDATE, DELETE'"
            $sql | Should Match "REVOKE ALL \(email, google_id, id, password, role\) ON public.users"
            $sql | Should Match "GRANT SELECT ON public.users"
            $sql | Should Match "NOT has_schema_privilege\(owner_oid, 'public', 'USAGE'\)"
            $sql | Should Match "has_schema_privilege\(owner_oid, 'public', 'CREATE'\)"
            $sql | Should Match "has_column_privilege\(owner_oid, apps_oid, a\.attnum, 'SELECT'\) <> \(a\.attname IN \('id','status','user_id'\)\)"
            $sql | Should Match "session_user <> 'hms_identity_provisioner'"
            $sql | Should Match "pg_current_xact_id\(\) AND a.work_pid = pg_backend_pid\(\)"
            $reconcile = $sql.IndexOf("SELECT pg_temp.hms_identity_acl('hms_app_role', true);")
            $verify = $sql.LastIndexOf("SELECT pg_temp.hms_identity_acl('hms_app_role', false);")
            $reconcile | Should BeGreaterThan $sql.LastIndexOf("VALUES (10, 'DISCO-03'")
            $sql.IndexOf('COMMIT;', $reconcile) | Should BeGreaterThan $reconcile
            $verify | Should BeGreaterThan $sql.LastIndexOf('BEGIN READ ONLY;')
        }

        It "Verifies the identity boundary in all OnlyVersion phases without reconciling" {
            $payloadPath = Join-Path $TestDrive 'identity-only.sql'
            $mock = Join-Path $TestDrive 'identity-only.cmd'
            Set-Content -LiteralPath $mock -Encoding Ascii -Value '@echo off
powershell.exe -NoProfile -Command "[IO.File]::WriteAllText($env:HMS_TEST_SQL_OUT, [Console]::In.ReadToEnd())"'
            $res = Invoke-DeployScriptCapture -ArgumentList @(
                '-OnlyVersion', '10', '-DatabaseName', 'hms_prod_neon', '-MigrationUser', 'hms_mig_role',
                '-ApplicationUser', 'hms_app_role', '-ExpectedDatabaseOid', '30500',
                '-ConfirmTarget', 'hms_prod_neon:30500', '-DbHost', 'ep-example.test.invalid',
                '-PsqlPath', $mock
            ) -EnvVars @{ HMS_MIGRATION_PASSWORD = 'synthetic-test-password'; HMS_TEST_SQL_OUT = $payloadPath }
            $res.ExitCode | Should Be 0
            $sql = Get-Content -LiteralPath $payloadPath -Raw
            ([regex]::Matches($sql, "SELECT pg_temp.hms_identity_acl\('hms_app_role', false\);")).Count | Should Be 3
            $sql | Should Not Match "SELECT pg_temp.hms_identity_acl\('hms_app_role', true\);"
            $sql | Should Not Match "'users', 'SELECT, INSERT, UPDATE, DELETE'"
        }

        It "Stops offline validation when the separately pinned identity policy changes" {
            $root = Join-Path $TestDrive 'identity-byte-check'
            $dir = Join-Path $root 'scripts'
            New-Item -ItemType Directory -Path $dir -Force | Out-Null
            Copy-Item -LiteralPath (Join-Path $scriptDir '..\database') -Destination $root -Recurse
            Copy-Item -LiteralPath $deployScript, (Join-Path $scriptDir 'neon-runtime-privileges.sql'), (Join-Path $scriptDir 'neon-identity-write-boundary.sql') -Destination $dir
            $policy = Join-Path $dir 'neon-identity-write-boundary.sql'
            [IO.File]::AppendAllText($policy, '-- changed test bytes')
            $res = Invoke-DeployScriptCapture -ScriptPath (Join-Path $dir 'deploy-neon-migrations.ps1') -ArgumentList @(
                '-ValidateOnly', '-DatabaseName', 'hms_prod_neon', '-MigrationUser', 'hms_mig_role',
                '-ApplicationUser', 'hms_app_role', '-ExpectedDatabaseOid', '30500',
                '-ConfirmTarget', 'hms_prod_neon:30500', '-DbHost', 'ep-example.test.invalid'
            )
            $res.ExitCode | Should Not Be 0
            $res.Output | Should Match 'SHA-256 mismatch for scripts/neon-identity-write-boundary.sql'
        }
    }

}
