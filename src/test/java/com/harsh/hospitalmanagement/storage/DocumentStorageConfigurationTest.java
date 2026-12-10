package com.harsh.hospitalmanagement.storage;

import com.harsh.hospitalmanagement.config.safety.SafetyTestProcessEnv;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentStorageConfigurationTest {

    // Independently generated RFC 3394 / AES-GCM envelopes using the existing HMSD v1 format.
    private static final String V1 = "SE1TRAEAAAABAgAAAB8JCQkJCQkJCQkJCQmN95XazI2HKtWovkF9eQHCA3JS20Xg23NorQlCIP9MAffTEKq8gTwoBVXatvvW+tZhr1jEjBhyfzXtGpSy2m4UsR6W77xTqEBUUmly3ns/OMnruqYCIpI=";
    private static final String V2 = "SE1TRAEAAAACAgAAAB8KCgoKCgoKCgoKCgrisYA/X497uphBj6/AWQc17LYL8PDDEWWlIyXS3uuJZikRGqwgpU+sFLxp5HWnulbchZ8kJaeCw/wUhn3kbKpoLShJKbj1ogHNb9XRNSaJYiRN04QlcuI=";
    private static final String KEY_V1 = "01".repeat(32);
    private static final String KEY_V2 = "02".repeat(32);
    private static final DocumentKey FIXTURE_KEY =
            DocumentKey.parse("verification/1/id-proof/00000000-0000-0000-0000-000000000001");

    @Test
    void matchesBothHistoricalEnvelopesAndKeepsTheConfiguredActiveVersion() throws Exception {
        Map<String, String> keys = Map.of("HMS_DOCUMENT_MASTER_KEY_V1", KEY_V1, "HMS_DOCUMENT_MASTER_KEY_V2", KEY_V2);
        try (var writer = DocumentStorageConfiguration.createEnvMasterKeyProvider(2, "03".repeat(32), keys)) {
            assertThat(writer.activeVersion()).isEqualTo(2);
            var cipher = new DocumentCipher(writer);
            for (String fixture : new String[]{V1, V2}) {
                assertThat(new String(cipher.decrypt(FIXTURE_KEY, Base64.getDecoder().decode(fixture)).bytes(),
                        java.nio.charset.StandardCharsets.US_ASCII)).isEqualTo("historical verification fixture");
            }
        }
    }

    @Test
    void v1FallbackCannotSatisfyMissingV2() {
        assertThatThrownBy(() -> DocumentStorageConfiguration.createEnvMasterKeyProvider(2, KEY_V1, Map.of()))
                .isInstanceOf(IOException.class).hasMessageContaining("HMS_DOCUMENT_MASTER_KEY_V2");
    }

    @Test
    void legacyScalarRemainsAValidV1Fallback() throws Exception {
        try (var keys = DocumentStorageConfiguration.createEnvMasterKeyProvider(1, KEY_V1, Map.of())) {
            assertThat(keys.activeVersion()).isEqualTo(1);
            assertThat(new DocumentCipher(keys).decrypt(FIXTURE_KEY, Base64.getDecoder().decode(V1)).bytes()).isNotEmpty();
        }
    }

    @TempDir Path temp;

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(DocumentStorageConfiguration.class);

    @Test
    void storageIsDisabledUnlessExplicitlyEnabled() {
        runner.withPropertyValues("hms.document-storage.root=" + temp.resolve("missing"))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(DocumentStorage.class);
                    assertThat(context).doesNotHaveBean(VerificationImageValidator.class);
                });
    }

    @Test
    void enabledStorageRequiresExplicitKeyConfiguration() {
        runner.withPropertyValues("hms.document-storage.enabled=true")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseMessage("Private storage requires a DPAPI key directory and a positive master-key version"));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void refusesAKeyDirectoryOnTheDocumentVolume() throws IOException {
        Path documents = WindowsDocumentStorageTest.protectedDirectory(temp.resolve("docs"));
        Path keys = WindowsDocumentStorageTest.protectedDirectory(temp.resolve("keys"));
        runner.withPropertyValues("hms.document-storage.enabled=true",
                        "hms.document-storage.root=" + documents,
                        "hms.document-storage.key-directory=" + keys,
                        "hms.document-storage.master-key-version=1")
                .run(context -> assertThat(context.getStartupFailure())
                        .hasRootCauseMessage("The DPAPI master-key directory must be on a separate NTFS volume"));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void startsSuccessfullyWhenConfiguredWithDistinctVolumes() throws Exception {
        byte[] masterKey = new byte[32];
        new java.security.SecureRandom().nextBytes(masterKey);
        byte[] validBlob = com.sun.jna.platform.win32.Crypt32Util.cryptProtectData(
                masterKey, WindowsDpapiMasterKeyProvider.purpose(1),
                com.sun.jna.platform.win32.WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null, null);

        var docFiles = org.mockito.Mockito.mock(PrivateFiles.class);
        org.mockito.Mockito.when(docFiles.volumeId()).thenReturn("VOLUME_DOCUMENTS_GUID_1");

        var keyFiles = org.mockito.Mockito.mock(PrivateFiles.class);
        org.mockito.Mockito.when(keyFiles.volumeId()).thenReturn("VOLUME_KEYS_GUID_2");
        org.mockito.Mockito.when(keyFiles.read(Path.of("v1.dpapi"), 16 * 1024)).thenReturn(validBlob);

        DocumentStorageConfiguration.PrivateFilesFactory factory = path ->
                path.toString().contains("docs") ? docFiles : keyFiles;

        new ApplicationContextRunner()
                .withBean(DocumentStorageConfiguration.class, () -> new DocumentStorageConfiguration(factory))
                .withPropertyValues(
                        "hms.document-storage.enabled=true",
                        "hms.document-storage.root=C:/HMS/docs",
                        "hms.document-storage.key-directory=D:/HMS/keys",
                        "hms.document-storage.master-key-version=1"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DocumentStorage.class);
                    assertThat(context).hasSingleBean(VerificationImageValidator.class);
                    assertThat(context).hasSingleBean(DocumentStorageConfiguration.StagingCleanupScheduler.class);
                });
    }

    @Test
    void schedulingBeansNotLoadedWhenStorageDisabled() {
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(DocumentStorageConfiguration.StagingCleanupScheduler.class);
            assertThat(context).doesNotHaveBean(DocumentStorage.class);
        });
    }

    @Test
    void rejectsUnsupportedProvider() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=unsupported"
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Unsupported document storage provider: unsupported"));
    }

    @Test
    void s3ProviderRequiresBucket() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3"
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("S3 private document storage requires a configured bucket (hms.document-storage.s3-bucket)"));
    }

    @Test
    void s3ProviderRequiresCredentials() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3",
                "hms.document-storage.s3-bucket=my-bucket",
                "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com"
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("S3 document storage requires access-key and secret-key (hms.document-storage.s3-access-key and hms.document-storage.s3-secret-key)"));
    }

    @Test
    void s3ProviderInitializesSuccessfullyWhenConfigured() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3",
                "hms.document-storage.s3-bucket=test-bucket",
                "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com",
                "hms.document-storage.s3-access-key=test-access-key",
                "hms.document-storage.s3-secret-key=test-secret-key",
                "hms.document-storage.master-key-version=1",
                "hms.document-storage.master-key-secret=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(DocumentStorage.class);
            assertThat(context.getBean(DocumentStorage.class)).isInstanceOf(S3DocumentStorage.class);
            assertThat(context).hasSingleBean(VerificationImageValidator.class);
        });
    }

    @Test
    void productionConfigurationFailsClosedWhenCredentialsMissing() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3"
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("S3 private document storage requires a configured bucket (hms.document-storage.s3-bucket)"));
    }

    @Test
    void malformedConfigurationRejectsInvalidMasterKeyHex() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3",
                "hms.document-storage.s3-bucket=my-bucket",
                "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com",
                "hms.document-storage.s3-access-key=my-key",
                "hms.document-storage.s3-secret-key=my-secret",
                "hms.document-storage.master-key-version=1",
                "hms.document-storage.master-key-secret=not-a-valid-hex-secret"
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void malformedConfigurationRejectsNegativeMasterKeyVersion() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3",
                "hms.document-storage.s3-bucket=my-bucket",
                "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com",
                "hms.document-storage.s3-access-key=my-key",
                "hms.document-storage.s3-secret-key=my-secret",
                "hms.document-storage.master-key-version=-1",
                "hms.document-storage.master-key-secret=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Private storage requires a positive master-key version"));
    }

    @Test
    void windowsDevelopmentDefaultsToWindowsProvider() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true"
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Private storage requires a DPAPI key directory and a positive master-key version"));
    }

    @Test
    void multiVersionKeyProviderAllowsUnwrappingHistoricalKeys() throws Exception {
        String keyV1 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        String keyV2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

        EnvMasterKeyProvider provider = new EnvMasterKeyProvider(2, java.util.Map.of(1, keyV1, 2, keyV2));

        assertThat(provider.activeVersion()).isEqualTo(2);
        assertThat(provider.hasKey(1)).isTrue();
        assertThat(provider.hasKey(2)).isTrue();

        byte[] originalDek = "12345678901234567890123456789012".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        EnvMasterKeyProvider v1Provider = new EnvMasterKeyProvider(1, keyV1);
        byte[] wrappedWithV1 = v1Provider.wrapDataKey(1, originalDek);

        byte[] unwrappedHistorical = provider.unwrapDataKey(1, wrappedWithV1);
        assertThat(unwrappedHistorical).isEqualTo(originalDek);

        byte[] wrappedWithV2 = provider.wrapDataKey(2, originalDek);
        byte[] unwrappedV2 = provider.unwrapDataKey(2, wrappedWithV2);
        assertThat(unwrappedV2).isEqualTo(originalDek);

        provider.close();
        v1Provider.close();
    }

    @Test
    void activeVersionEncryptsWithSelectedKeyEvenWhenV1PopulatedAndPreservesHistoricalReads() throws Exception {
        String keyV3 = "03".repeat(32);
        Map<String, String> env = Map.of(
                "HMS_DOCUMENT_MASTER_KEY_V1", KEY_V1,
                "HMS_DOCUMENT_MASTER_KEY_V2", KEY_V2,
                "HMS_DOCUMENT_MASTER_KEY_V3", keyV3
        );
        VerificationImageValidator.ValidatedImage sample = tinyPng();

        byte[] historicalV1Blob;
        try (var v1Only = DocumentStorageConfiguration.createEnvMasterKeyProvider(1, null,
                Map.of("HMS_DOCUMENT_MASTER_KEY_V1", KEY_V1))) {
            historicalV1Blob = new DocumentCipher(v1Only).encrypt(FIXTURE_KEY, sample);
            assertThat(ByteBuffer.wrap(historicalV1Blob).getInt(5)).isEqualTo(1);
        }

        try (var activeV2 = DocumentStorageConfiguration.createEnvMasterKeyProvider(2, KEY_V1, env)) {
            assertThat(activeV2.activeVersion()).isEqualTo(2);
            var cipher = new DocumentCipher(activeV2);
            byte[] newV2Blob = cipher.encrypt(FIXTURE_KEY, sample);
            assertThat(ByteBuffer.wrap(newV2Blob).getInt(5)).isEqualTo(2);
            assertThat(cipher.decrypt(FIXTURE_KEY, historicalV1Blob).bytes()).isEqualTo(sample.encoded());
            assertThat(cipher.decrypt(FIXTURE_KEY, newV2Blob).bytes()).isEqualTo(sample.encoded());

            try (var v1Only = DocumentStorageConfiguration.createEnvMasterKeyProvider(1, null,
                    Map.of("HMS_DOCUMENT_MASTER_KEY_V1", KEY_V1));
                 var v2Only = DocumentStorageConfiguration.createEnvMasterKeyProvider(2, null,
                         Map.of("HMS_DOCUMENT_MASTER_KEY_V2", KEY_V2))) {
                assertThatThrownBy(() -> new DocumentCipher(v1Only).decrypt(FIXTURE_KEY, newV2Blob))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("version 2");
                assertThat(new DocumentCipher(v2Only).decrypt(FIXTURE_KEY, newV2Blob).bytes())
                        .isEqualTo(sample.encoded());
            }
        }
    }

    @Test
    void populatedV1KeyInEnvironmentCannotSatisfyMissingTargetVersion() {
        Map<String, String> v1OnlyEnv = Map.of(
                "HMS_DOCUMENT_MASTER_KEY", KEY_V1,
                "HMS_DOCUMENT_MASTER_KEY_V1", KEY_V1
        );
        assertThatThrownBy(() -> DocumentStorageConfiguration.createEnvMasterKeyProvider(2, KEY_V1, v1OnlyEnv))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HMS_DOCUMENT_MASTER_KEY_V2");
        assertThatThrownBy(() -> DocumentStorageConfiguration.createEnvMasterKeyProvider(
                2, null, Map.of("HMS_DOCUMENT_MASTER_KEY_V02", KEY_V2, "HMS_DOCUMENT_MASTER_KEY_V1", KEY_V1)))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("HMS_DOCUMENT_MASTER_KEY_V2");
    }

    @Test
    void rejectsZeroOrNonNumericMasterKeyVersionAndInvalidKeysInContext() {
        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3",
                "hms.document-storage.s3-bucket=my-bucket",
                "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com",
                "hms.document-storage.s3-access-key=my-key",
                "hms.document-storage.s3-secret-key=my-secret",
                "hms.document-storage.master-key-version=0",
                "hms.document-storage.master-key-secret=" + KEY_V1
        ).run(context -> assertThat(context.getStartupFailure())
                .hasRootCauseMessage("Private storage requires a positive master-key version"));

        runner.withPropertyValues(
                "hms.document-storage.enabled=true",
                "hms.document-storage.provider=s3",
                "hms.document-storage.s3-bucket=my-bucket",
                "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com",
                "hms.document-storage.s3-access-key=my-key",
                "hms.document-storage.s3-secret-key=my-secret",
                "hms.document-storage.master-key-version=v2"
        ).run(context -> assertThat(context.getStartupFailure()).isNotNull());

        assertThatThrownBy(() -> DocumentStorageConfiguration.createEnvMasterKeyProvider(
                2, null, Map.of("HMS_DOCUMENT_MASTER_KEY_V1", "bad", "HMS_DOCUMENT_MASTER_KEY_V2", KEY_V2)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void prodPropertiesBindMasterKeyVersionWithoutPinningSecretToV1() throws Exception {
        var props = new Properties();
        try (var stream = new ClassPathResource("application-prod.properties").getInputStream()) {
            props.load(stream);
        }
        assertThat(props.getProperty("hms.document-storage.master-key-version"))
                .isEqualTo("${HMS_DOCUMENT_MASTER_KEY_VERSION:1}");
        assertThat(props.containsKey("hms.document-storage.master-key-secret")).isFalse();
    }

    @Test
    void rejectsNonHttpsOrCredentialedOrParameterizedS3Endpoint() {
        for (String badEndpoint : new String[]{
                "http://s3.us-east-1.amazonaws.com",
                "https://user:pass@s3.us-east-1.amazonaws.com",
                "https://s3.us-east-1.amazonaws.com?prefix=evil",
                "https://s3.us-east-1.amazonaws.com#frag"
        }) {
            runner.withPropertyValues(
                    "hms.document-storage.enabled=true",
                    "hms.document-storage.provider=s3",
                    "hms.document-storage.s3-bucket=my-bucket",
                    "hms.document-storage.s3-endpoint=" + badEndpoint,
                    "hms.document-storage.s3-access-key=my-key",
                    "hms.document-storage.s3-secret-key=my-secret",
                    "hms.document-storage.master-key-version=1",
                    "hms.document-storage.master-key-secret=" + KEY_V1
            ).run(context -> assertThat(context.getStartupFailure())
                    .hasRootCauseMessage("S3 document storage requires an HTTPS endpoint without embedded credentials"));
        }
    }

    @Test
    void contextResolvesActiveAndHistoricalKeysFromSpringEnvironmentAndRejectsMissingTargetVersion() {
        SafetyTestProcessEnv.runWith(Map.of(), () -> {
            runner.withPropertyValues(
                    "hms.document-storage.enabled=true",
                    "hms.document-storage.provider=s3",
                    "hms.document-storage.s3-bucket=my-bucket",
                    "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com",
                    "hms.document-storage.s3-access-key=my-key",
                    "hms.document-storage.s3-secret-key=my-secret",
                    "hms.document-storage.master-key-version=2",
                    "HMS_DOCUMENT_MASTER_KEY_V1=" + KEY_V1,
                    "HMS_DOCUMENT_MASTER_KEY_V2=" + KEY_V2
            ).run(context -> {
                assertThat(context).hasNotFailed();
                EnvMasterKeyProvider provider = context.getBean(EnvMasterKeyProvider.class);
                assertThat(provider.activeVersion()).isEqualTo(2);
                assertThat(provider.hasKey(1)).isTrue();
                assertThat(provider.hasKey(2)).isTrue();
                try {
                    assertThat(new DocumentCipher(provider).decrypt(FIXTURE_KEY, Base64.getDecoder().decode(V1)).bytes())
                            .asString(StandardCharsets.US_ASCII)
                            .isEqualTo("historical verification fixture");
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });

            runner.withPropertyValues(
                    "hms.document-storage.enabled=true",
                    "hms.document-storage.provider=s3",
                    "hms.document-storage.s3-bucket=my-bucket",
                    "hms.document-storage.s3-endpoint=https://s3.us-east-1.amazonaws.com",
                    "hms.document-storage.s3-access-key=my-key",
                    "hms.document-storage.s3-secret-key=my-secret",
                    "hms.document-storage.master-key-version=2",
                    "HMS_DOCUMENT_MASTER_KEY_V1=" + KEY_V1
            ).run(context -> assertThat(context.getStartupFailure())
                    .hasRootCauseMessage("S3 document storage requires HMS_DOCUMENT_MASTER_KEY_V2"));
        });
    }

    private static VerificationImageValidator.ValidatedImage tinyPng() throws IOException {
        var img = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, 0x112233);
        var png = new ByteArrayOutputStream();
        ImageIO.write(img, "png", png);
        return new VerificationImageValidator().validate("image/png", new ByteArrayInputStream(png.toByteArray()));
    }
}
