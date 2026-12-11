package com.otilm.discovery.ip.api.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.otilm.api.model.client.connector.v2.HealthStatus;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * The application itself is live and accepting traffic here, and only its database is unreachable. That alone has to
 * take the connector out of rotation, so this holds the readiness group to including the database.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
class HealthControllerDatabaseDownTest {

    private static final String HEALTH = "/v2/health";

    private static final String CONNECTION_STRING = "jdbc:postgresql://db.internal:5432/ilm";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final AtomicInteger DATABASE_CHECKS = new AtomicInteger();

    @Autowired
    private TestRestTemplate rest;

    /** Replaces the datasource's indicator under the name Spring Boot gives it, so it reports as {@code db}. */
    @TestConfiguration
    static class UnreachableDatabase {

        @Bean
        HealthIndicator dbHealthIndicator() {
            return () -> {
                DATABASE_CHECKS.incrementAndGet();
                return Health.down().withDetail("url", CONNECTION_STRING).build();
            };
        }
    }

    @BeforeEach
    void resetChecks() {
        DATABASE_CHECKS.set(0);
    }

    @Test
    void answersUnavailableOnReadinessWhileTheDatabaseIsDown() throws Exception {
        ResponseEntity<String> readiness = rest.getForEntity(HEALTH + "/readiness", String.class);

        Assertions.assertEquals(HttpStatus.SERVICE_UNAVAILABLE, readiness.getStatusCode());
        Assertions
                .assertEquals(HealthStatus.DOWN.getCode(), JSON.readTree(readiness.getBody()).path("status").asText());
    }

    @Test
    void answersUnavailableOnTheWholeReportWhileTheDatabaseIsDown() throws Exception {
        ResponseEntity<String> health = rest.getForEntity(HEALTH, String.class);
        JsonNode body = JSON.readTree(health.getBody());

        Assertions.assertEquals(HttpStatus.SERVICE_UNAVAILABLE, health.getStatusCode());
        Assertions.assertEquals(HealthStatus.DOWN.getCode(), body.path("status").asText());
        Assertions.assertEquals(HealthStatus.UP.getCode(), body.at("/components/liveness/status").asText());
        Assertions.assertEquals(HealthStatus.DOWN.getCode(), body.at("/components/readiness/status").asText());
        Assertions.assertEquals(HealthStatus.DOWN.getCode(), body.at("/components/database/status").asText());
    }

    /** The database is not something a restart fixes, so liveness stays up and the connector is not killed for it. */
    @Test
    void keepsReportingLivenessWhileTheDatabaseIsDown() throws Exception {
        ResponseEntity<String> liveness = rest.getForEntity(HEALTH + "/liveness", String.class);

        Assertions.assertEquals(HttpStatus.OK, liveness.getStatusCode());
        Assertions.assertEquals(HealthStatus.UP.getCode(), JSON.readTree(liveness.getBody()).path("status").asText());
    }

    /** What the failing indicator reports in its details stays out of every probe's answer. */
    @Test
    void publishesNoDetailsOfTheFailure() {
        for (String path : new String[]{HEALTH, HEALTH + "/liveness", HEALTH + "/readiness"}) {
            String body = rest.getForEntity(path, String.class).getBody();

            Assertions.assertFalse(body.contains(CONNECTION_STRING), "the failure's details leaked from " + path);
        }
    }

    /**
     * While the database is unreachable every check waits for a connection, so the whole report checks it once and
     * reuses the readiness group's answer for its database component.
     */
    @Test
    void checksTheDatabaseOncePerReport() {
        rest.getForEntity(HEALTH, String.class);

        Assertions.assertEquals(1, DATABASE_CHECKS.get());
    }
}
