package com.harsh.hospitalmanagement.config.safety;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.core.env.Environment;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Collectors;

/** Shared pgJDBC trust configuration for the primary pool and independently authenticated logins. */
public final class JdbcTls {
    public static final String CA_FILE = "HMS_JDBC_CA_FILE";

    private JdbcTls() {
    }

    public static Properties verifiedProperties(Environment environment) {
        String configured = DatabaseSafetyValidator.resolveProcessEnv(environment, CA_FILE);
        if (configured == null || configured.isBlank()) {
            throw new DatabaseSafetyException(CA_FILE + " is required for verified JDBC TLS");
        }
        Path ca;
        try {
            ca = Path.of(configured.trim()).normalize();
        } catch (InvalidPathException e) {
            throw new DatabaseSafetyException(CA_FILE + " must be a valid absolute path to a CA bundle");
        }
        if (!ca.isAbsolute() || !Files.isRegularFile(ca) || !Files.isReadable(ca)) {
            throw new DatabaseSafetyException(CA_FILE + " must point to a readable CA bundle at an absolute path");
        }

        Properties properties = new Properties();
        properties.setProperty("sslmode", "verify-full");
        properties.setProperty("sslrootcert", ca.toString());
        properties.setProperty("gssEncMode", "disable");
        return properties;
    }

    static void configurePool(HikariDataSource hikari, Environment environment) {
        Properties tls = verifiedProperties(environment);
        String rawUrl = hikari.getJdbcUrl();
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new DatabaseSafetyException("Hikari JDBC URL is required for verified TLS");
        }
        String[] url = rawUrl.trim().split("\\?", 2);
        Properties driver = hikari.getDataSourceProperties();
        // URL properties take precedence in pgJDBC. Remove all caller-supplied TLS/service
        // options from both sources before applying the shared trust configuration.
        if (url.length == 2) {
            String query = Arrays.stream(url[1].split("&"))
                    .filter(option -> !option.isBlank())
                    .filter(option -> !managed(option.split("=", 2)[0]))
                    .collect(Collectors.joining("&"));
            hikari.setJdbcUrl(query.isEmpty() ? url[0] : url[0] + "?" + query);
        } else {
            hikari.setJdbcUrl(url[0]);
        }
        driver.keySet().removeIf(name -> managed(name.toString()));
        tls.forEach((name, value) -> hikari.addDataSourceProperty(name.toString(), value));
    }

    static void assertPoolVerified(HikariDataSource hikari, Environment environment) {
        Properties expected = verifiedProperties(environment);
        String rawUrl = hikari.getJdbcUrl();
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new DatabaseSafetyException("Hikari JDBC URL is required for verified TLS");
        }
        String[] url = rawUrl.trim().split("\\?", 2);
        if (url.length == 2 && Arrays.stream(url[1].split("&"))
                .filter(option -> !option.isBlank())
                .anyMatch(option -> managed(option.split("=", 2)[0]))) {
            throw new DatabaseSafetyException("Production JDBC URL must not override managed TLS options");
        }
        Properties driver = hikari.getDataSourceProperties();
        if (driver == null || !expected.getProperty("sslmode").equals(driver.getProperty("sslmode"))
                || !expected.getProperty("sslrootcert").equals(driver.getProperty("sslrootcert"))
                || !expected.getProperty("gssEncMode").equals(driver.getProperty("gssEncMode"))) {
            throw new DatabaseSafetyException("Production HikariDataSource is missing verified TLS configuration");
        }
    }

    private static boolean managed(String name) {
        String decoded;
        try {
            decoded = URLDecoder.decode(name, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new DatabaseSafetyException("JDBC URL contains malformed query parameter encoding", e);
        }
        String key = decoded.trim().toLowerCase(Locale.ROOT);
        return key.startsWith("ssl") || "gssencmode".equals(key) || "service".equals(key);
    }
}
