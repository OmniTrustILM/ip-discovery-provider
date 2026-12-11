package com.otilm.discovery.ip.api.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.otilm.api.model.client.connector.v2.HealthStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * The platform reads this connector's state here, and an orchestrator decides on the status code, so what the report
 * says and what it is answered with have to agree.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureTestRestTemplate
class HealthControllerImplTest {

    private static final String HEALTH = "/v2/health";

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ApplicationContext context;

    /** Whatever a test here changed, the application is left live and accepting traffic for the tests that follow. */
    @AfterEach
    void restoreAvailability() {
        AvailabilityChangeEvent.publish(context, LivenessState.CORRECT);
        AvailabilityChangeEvent.publish(context, ReadinessState.ACCEPTING_TRAFFIC);
    }

    @Test
    void reportsTheConnectorAndItsComponents() throws Exception {
        ResponseEntity<String> response = rest.getForEntity(HEALTH, String.class);
        JsonNode body = JSON.readTree(response.getBody());

        Assertions.assertEquals(HttpStatus.OK, response.getStatusCode());
        Assertions.assertEquals(HealthStatus.UP.getCode(), body.path("status").asText());
        Assertions.assertEquals(HealthStatus.UP.getCode(), body.at("/components/liveness/status").asText());
        Assertions.assertEquals(HealthStatus.UP.getCode(), body.at("/components/readiness/status").asText());
        Assertions.assertEquals(HealthStatus.UP.getCode(), body.at("/components/database/status").asText());
    }

    @Test
    void reportsEachProbeOnItsOwn() throws Exception {
        ResponseEntity<String> liveness = rest.getForEntity(HEALTH + "/liveness", String.class);
        JsonNode livenessBody = JSON.readTree(liveness.getBody());
        Assertions.assertEquals(HttpStatus.OK, liveness.getStatusCode());
        Assertions.assertEquals(HealthStatus.UP.getCode(), livenessBody.path("status").asText());
        Assertions.assertEquals(HealthStatus.UP.getCode(), livenessBody.at("/components/liveness/status").asText());

        ResponseEntity<String> readiness = rest.getForEntity(HEALTH + "/readiness", String.class);
        JsonNode readinessBody = JSON.readTree(readiness.getBody());
        Assertions.assertEquals(HttpStatus.OK, readiness.getStatusCode());
        Assertions.assertEquals(HealthStatus.UP.getCode(), readinessBody.path("status").asText());
        Assertions.assertEquals(HealthStatus.UP.getCode(), readinessBody.at("/components/readiness/status").asText());
    }

    /**
     * An application that has stopped accepting traffic must be answered with a code the orchestrator routes away from,
     * not only with a body saying so.
     */
    @Test
    void answersUnavailableWhenTheConnectorStopsAcceptingTraffic() throws Exception {
        AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);

        ResponseEntity<String> readiness = rest.getForEntity(HEALTH + "/readiness", String.class);
        Assertions.assertEquals(HttpStatus.SERVICE_UNAVAILABLE, readiness.getStatusCode());
        Assertions
                .assertEquals(HealthStatus.OUT_OF_SERVICE.getCode(),
                        JSON.readTree(readiness.getBody()).path("status").asText());

        ResponseEntity<String> health = rest.getForEntity(HEALTH, String.class);
        JsonNode healthBody = JSON.readTree(health.getBody());
        Assertions.assertEquals(HttpStatus.SERVICE_UNAVAILABLE, health.getStatusCode());
        Assertions.assertEquals(HealthStatus.OUT_OF_SERVICE.getCode(), healthBody.path("status").asText());
        Assertions.assertEquals(HealthStatus.UP.getCode(), healthBody.at("/components/liveness/status").asText());
    }

    /** Liveness is about the application itself, so it stays up while the connector is refusing traffic. */
    @Test
    void keepsReportingLivenessWhileRefusingTraffic() throws Exception {
        AvailabilityChangeEvent.publish(context, ReadinessState.REFUSING_TRAFFIC);

        ResponseEntity<String> liveness = rest.getForEntity(HEALTH + "/liveness", String.class);
        Assertions.assertEquals(HttpStatus.OK, liveness.getStatusCode());
        Assertions.assertEquals(HealthStatus.UP.getCode(), JSON.readTree(liveness.getBody()).path("status").asText());
    }

    /** A broken application cannot recover, so liveness answers with a code the orchestrator restarts it on. */
    @Test
    void answersUnavailableWhenTheConnectorIsBroken() throws Exception {
        AvailabilityChangeEvent.publish(context, LivenessState.BROKEN);

        ResponseEntity<String> liveness = rest.getForEntity(HEALTH + "/liveness", String.class);
        Assertions.assertEquals(HttpStatus.SERVICE_UNAVAILABLE, liveness.getStatusCode());
        Assertions.assertEquals(HealthStatus.DOWN.getCode(), JSON.readTree(liveness.getBody()).path("status").asText());

        ResponseEntity<String> health = rest.getForEntity(HEALTH, String.class);
        JsonNode healthBody = JSON.readTree(health.getBody());
        Assertions.assertEquals(HttpStatus.SERVICE_UNAVAILABLE, health.getStatusCode());
        Assertions.assertEquals(HealthStatus.DOWN.getCode(), healthBody.path("status").asText());
        Assertions.assertEquals(HealthStatus.DOWN.getCode(), healthBody.at("/components/liveness/status").asText());
    }

    /**
     * A health indicator's details can name a host or a connection string, and this endpoint answers without
     * credentials, so only the status of each component is published.
     */
    @Test
    void publishesNoDetailsOfItsComponents() throws Exception {
        JsonNode body = JSON.readTree(rest.getForEntity(HEALTH, String.class).getBody());

        for (JsonNode component : body.path("components")) {
            Assertions.assertTrue(component.path("details").isNull() || component.path("details").isMissingNode());
        }
        Assertions.assertFalse(body.toString().contains("jdbc:"), "a connection string leaked into the report");
    }
}
