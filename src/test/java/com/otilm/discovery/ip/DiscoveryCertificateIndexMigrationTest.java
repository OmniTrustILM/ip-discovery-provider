package com.otilm.discovery.ip;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * Applies the shipped migrations to H2 in PostgreSQL mode, each test on a database that lives only while the test holds
 * its connection.
 */
class DiscoveryCertificateIndexMigrationTest {

    private static final String RUN_INDEX = "ip_discovery_certificate_discovery_id_id_idx";

    private static final String LAST_VERSION_BEFORE_INDEX = "202211111930";

    private static final String RUN_INDEX_VERSION = "202612071000";

    private final String url = "jdbc:h2:mem:index-" + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;INIT=CREATE SCHEMA IF NOT EXISTS network";

    /**
     * A run's results are read a page at a time in id order, so the index leads with the run and then the id: an index
     * on the run alone still leaves PostgreSQL walking the primary key or sorting the whole run for each page.
     */
    @Test
    void indexesTheCertificateTableByRunThenId() throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            flyway().load().migrate();

            Assertions.assertEquals(List.of("discovery_id", "id"), indexColumns(connection));
        }
    }

    /**
     * An installation may already have created the index by hand under this name, and the migration must still apply
     * there rather than stop the connector from starting.
     */
    @Test
    void appliesWhereAnIndexOfTheSameNameAlreadyExists() throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, "sa", "")) {
            flyway().target(LAST_VERSION_BEFORE_INDEX).load().migrate();
            try (Statement statement = connection.createStatement()) {
                statement
                        .execute("CREATE INDEX " + RUN_INDEX
                                + " ON network.ip_discovery_certificate (discovery_id, id)");
            }

            // Pinned, so a later migration does not change how many this run applies.
            MigrateResult result = flyway().target(RUN_INDEX_VERSION).load().migrate();

            Assertions.assertTrue(result.success);
            Assertions.assertEquals(1, result.migrationsExecuted);
            Assertions.assertEquals(List.of("discovery_id", "id"), indexColumns(connection));
        }
    }

    private FluentConfiguration flyway() {
        // The schema and history table application.yml configures.
        return Flyway.configure().dataSource(url, "sa", "").schemas("network").table("network_schema_history");
    }

    private static List<String> indexColumns(Connection connection) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (PreparedStatement query = connection
                .prepareStatement("SELECT column_name FROM information_schema.index_columns"
                        + " WHERE index_name = ? ORDER BY ordinal_position")) {
            query.setString(1, RUN_INDEX);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    columns.add(rows.getString(1));
                }
            }
        }
        return columns;
    }
}
