package com.otilm.discovery.ip.api.v2;

import com.otilm.api.model.client.connector.v2.HealthInfo;
import com.otilm.api.model.client.connector.v2.HealthStatus;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.health.actuate.endpoint.HealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.actuate.endpoint.IndicatedHealthDescriptor;
import org.springframework.boot.health.contributor.Status;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The paths the running application does not take: a deployment that publishes no probe groups, and statuses its own
 * indicators never report. Each is answered without Spring wiring, from the parts the controller reads.
 */
class HealthControllerStatusTest {

    private final ApplicationAvailability availability = mock(ApplicationAvailability.class);

    private final HealthEndpoint healthEndpoint = mock(HealthEndpoint.class);

    private final MockHttpServletResponse response = new MockHttpServletResponse();

    private final HealthControllerImpl controller = new HealthControllerImpl(availability, healthEndpoint, response);

    /** What {@code healthForPath} answers for each path; a path not in here has no group or indicator. */
    private final Map<String, HealthDescriptor> health = new HashMap<>();

    @BeforeEach
    void answerFromTheMap() {
        when(healthEndpoint.healthForPath(any())).thenAnswer(call -> health.get(call.<String>getArgument(0)));
        when(availability.getLivenessState()).thenReturn(LivenessState.CORRECT);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
    }

    /** HealthDescriptor is sealed and its subclasses cannot be built outside Spring Boot, so one is mocked. */
    private static HealthDescriptor reporting(Status status) {
        IndicatedHealthDescriptor descriptor = mock(IndicatedHealthDescriptor.class);
        when(descriptor.getStatus()).thenReturn(status);
        return descriptor;
    }

    @Test
    void answersFromAvailabilityWhenNoProbeGroupsArePublished() {
        health.put("db", reporting(Status.UP));

        HealthInfo info = controller.checkHealth();

        Assertions.assertEquals(HealthStatus.UP, info.getStatus());
        Assertions.assertEquals(HealthStatus.UP, info.getComponents().get("readiness").getStatus());
        Assertions.assertEquals(200, response.getStatus());
    }

    @Test
    void reportsABrokenApplicationAsDownWithoutAGroup() {
        when(availability.getLivenessState()).thenReturn(LivenessState.BROKEN);

        HealthInfo info = controller.checkHealthLiveness();

        Assertions.assertEquals(HealthStatus.DOWN, info.getStatus());
        Assertions.assertEquals(503, response.getStatus());
    }

    @Test
    void reportsAnApplicationRefusingTrafficAsOutOfServiceWithoutAGroup() {
        when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);

        HealthInfo info = controller.checkHealthReadiness();

        Assertions.assertEquals(HealthStatus.OUT_OF_SERVICE, info.getStatus());
        Assertions.assertEquals(503, response.getStatus());
    }

    /** Readiness is about the application accepting requests, so it does not ask the database. */
    @Test
    void reportsReadinessWithoutCheckingTheDatabase() {
        HealthInfo info = controller.checkHealthReadiness();

        Assertions.assertEquals(HealthStatus.UP, info.getStatus());
        Assertions.assertEquals(200, response.getStatus());
        verify(healthEndpoint, never()).healthForPath("db");
    }

    /** A database nothing reports on is not known to be up, so a connector that serves is only degraded. */
    @Test
    void reportsTheConnectorAsDegradedWhenNothingReportsOnTheDatabase() {
        HealthInfo info = controller.checkHealth();

        Assertions.assertEquals(HealthStatus.UNKNOWN, info.getComponents().get("database").getStatus());
        Assertions.assertEquals(HealthStatus.UP, info.getComponents().get("readiness").getStatus());
        Assertions.assertEquals(HealthStatus.DEGRADED, info.getStatus());
        Assertions.assertEquals(200, response.getStatus());
    }

    /** The contract treats a degraded connector as serving, so it is reported as such and answered with 200. */
    @Test
    void reportsADegradedGroupAsDegradedAndServing() {
        health.put("readiness", reporting(new Status("DEGRADED")));

        HealthInfo info = controller.checkHealthReadiness();

        Assertions.assertEquals(HealthStatus.DEGRADED, info.getStatus());
        Assertions.assertEquals(200, response.getStatus());
    }

    /** Only v1 needs the database, so a connector that serves without it is degraded and still answered with 200. */
    @Test
    void reportsTheConnectorAsDegradedWhileTheDatabaseIsDown() {
        health.put("liveness", reporting(Status.UP));
        health.put("readiness", reporting(Status.UP));
        health.put("db", reporting(Status.DOWN));

        HealthInfo info = controller.checkHealth();

        Assertions.assertEquals(HealthStatus.UP, info.getComponents().get("readiness").getStatus());
        Assertions.assertEquals(HealthStatus.DOWN, info.getComponents().get("database").getStatus());
        Assertions.assertEquals(HealthStatus.DEGRADED, info.getStatus());
        Assertions.assertEquals(200, response.getStatus());
    }

    /**
     * A connector that does not serve is reported as such, not softened to degraded because the database is down too.
     */
    @Test
    void keepsReportingAConnectorThatDoesNotServeWhileTheDatabaseIsDown() {
        health.put("liveness", reporting(Status.UP));
        health.put("readiness", reporting(Status.OUT_OF_SERVICE));
        health.put("db", reporting(Status.DOWN));

        HealthInfo info = controller.checkHealth();

        Assertions.assertEquals(HealthStatus.OUT_OF_SERVICE, info.getStatus());
        Assertions.assertEquals(503, response.getStatus());
    }

    @Test
    void reportsAStatusItDoesNotRecogniseAsUnknown() {
        health.put("liveness", reporting(new Status("WARMING_UP")));

        HealthInfo info = controller.checkHealthLiveness();

        Assertions.assertEquals(HealthStatus.UNKNOWN, info.getStatus());
        Assertions.assertEquals(503, response.getStatus());
    }
}
