package com.harsh.hospitalmanagement.config.safety;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReleaseAttestationGateTest {
    private static final String EXPECTED_DIGEST = "a".repeat(64);
    private static final String VERSION_NINE_DIGEST = "b".repeat(64);

    @Test
    void matchingDigestAndRestrictedRuntimeRoleAllowStartup() throws Exception {
        JdbcTemplate jdbc = attestedMetadata(EXPECTED_DIGEST);
        when(jdbc.execute(org.mockito.ArgumentMatchers.<ConnectionCallback<String>>any())).thenReturn(EXPECTED_DIGEST);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class))).thenReturn(false);

        assertThatCode(() -> new ReleaseAttestationGate(jdbc, "42").verifyBeforeWebServerStartup())
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "invalid-digest"})
    void invalidLatestDigestBlocksStartupBeforeExecutingCatalogQuery(String digest) throws Exception {
        assertStartupBlockedBeforeCatalogQuery(attestedMetadata(ledger(digest)));
    }

    @Test
    void catalogMatchingOnlyVersionNineBlocksStartup() throws Exception {
        JdbcTemplate jdbc = attestedMetadata(EXPECTED_DIGEST);
        when(jdbc.execute(org.mockito.ArgumentMatchers.<ConnectionCallback<String>>any())).thenReturn(VERSION_NINE_DIGEST);
        assertStartupBlocked(jdbc);
    }

    @Test
    void missingRoleResultCannotPassStartup() throws Exception {
        JdbcTemplate jdbc = attestedMetadata(EXPECTED_DIGEST);
        when(jdbc.execute(org.mockito.ArgumentMatchers.<ConnectionCallback<String>>any())).thenReturn(EXPECTED_DIGEST);
        assertStartupBlocked(jdbc);
    }

    @Test
    void missingReleaseTargetBlocksStartup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), any(org.springframework.jdbc.core.RowMapper.class)))
                .thenReturn(new ReleaseAttestationGate.Identity("hms", "runtime", 42L, 180001));
        when(jdbc.queryForObject(anyString(), any(Class.class))).thenReturn(0);

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "42").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");
    }

    @Test
    void missingVersionTenBlocksStartupBeforeExecutingCatalogQuery() throws Exception {
        var entries = ledger(EXPECTED_DIGEST);
        entries.removeLast();

        assertStartupBlockedBeforeCatalogQuery(attestedMetadata(entries));
    }

    @Test
    void existingMigrationChecksumMismatchBlocksStartupBeforeExecutingCatalogQuery() throws Exception {
        var entries = ledger(EXPECTED_DIGEST);
        var versionNine = entries.get(8);
        var changed = new ReleaseAttestationGate.Migration(9, versionNine.migration().id(),
                "0".repeat(64));
        entries.set(8, new ReleaseAttestationGate.LedgerEntry(changed, versionNine.catalogDigest()));

        assertStartupBlockedBeforeCatalogQuery(attestedMetadata(entries));
    }

    @Test
    void blankExpectedOidBlocksStartup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), any(org.springframework.jdbc.core.RowMapper.class)))
                .thenReturn(new ReleaseAttestationGate.Identity("hms", "runtime", 42L, 180001));

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "   ").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, null).verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");
    }

    @Test
    void invalidExpectedOidBlocksStartup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), any(org.springframework.jdbc.core.RowMapper.class)))
                .thenReturn(new ReleaseAttestationGate.Identity("hms", "runtime", 42L, 180001));

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "not-a-number").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "0").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "-42").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");
    }

    @Test
    void mismatchedExpectedOidBlocksStartup() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), any(org.springframework.jdbc.core.RowMapper.class)))
                .thenReturn(new ReleaseAttestationGate.Identity("hms", "runtime", 42L, 180001));

        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "99").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("startup blocked");
    }

    private static List<ReleaseAttestationGate.LedgerEntry> ledger(String latestDigest) throws Exception {
        var entries = new ArrayList<ReleaseAttestationGate.LedgerEntry>();
        var migrations = Pattern.compile("\"version\": (\\d+), \"id\": \"([^\"]+)\","
                        + " \"path\": \"[^\"]+\", \"sha256\": \"([0-9a-f]{64})\"")
                .matcher(Files.readString(Path.of("database/migration-manifest.json")));
        while (migrations.find()) {
            var migration = new ReleaseAttestationGate.Migration(Integer.parseInt(migrations.group(1)),
                    migrations.group(2), migrations.group(3));
            entries.add(new ReleaseAttestationGate.LedgerEntry(migration,
                    migration.version() == 10 ? latestDigest : VERSION_NINE_DIGEST));
        }
        return entries;
    }

    private static JdbcTemplate attestedMetadata(String digest) throws Exception {
        return attestedMetadata(ledger(digest));
    }

    private static JdbcTemplate attestedMetadata(List<ReleaseAttestationGate.LedgerEntry> entries) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), org.mockito.ArgumentMatchers.<RowMapper<ReleaseAttestationGate.Identity>>any()))
                .thenReturn(new ReleaseAttestationGate.Identity("hms", "runtime", 42L, 180001));
        when(jdbc.queryForObject(anyString(), eq(Integer.class))).thenReturn(1);
        when(jdbc.query(anyString(), org.mockito.ArgumentMatchers.<RowMapper<ReleaseAttestationGate.LedgerEntry>>any()))
                .thenReturn(entries);
        return jdbc;
    }

    private static void assertStartupBlockedBeforeCatalogQuery(JdbcTemplate jdbc) {
        assertStartupBlocked(jdbc);
        verify(jdbc, never()).execute(org.mockito.ArgumentMatchers.<ConnectionCallback<String>>any());
    }

    private static void assertStartupBlocked(JdbcTemplate jdbc) {
        assertThatThrownBy(() -> new ReleaseAttestationGate(jdbc, "42").verifyBeforeWebServerStartup())
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("startup blocked");
    }
}
