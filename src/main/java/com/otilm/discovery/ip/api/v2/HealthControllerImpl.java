package com.otilm.discovery.ip.api.v2;

import com.otilm.api.interfaces.connector.common.v2.HealthController;
import com.otilm.api.model.client.connector.v2.HealthInfo;
import com.otilm.api.model.client.connector.v2.HealthInfoComponent;
import com.otilm.api.model.client.connector.v2.HealthStatus;
import com.otilm.discovery.ip.ConnectorV2Api;
import jakarta.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.LivenessState;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.boot.health.actuate.endpoint.CompositeHealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.boot.health.contributor.Status;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reports whether this connector is running, and whether it can serve requests.
 *
 * <p>
 * A v2 run keeps no state here, since its checkpoint lives in Core, but the process still owns a datasource, Flyway and
 * the v1 repositories. Liveness and readiness therefore come from the application's health groups of the same name, and
 * readiness covers the database. A deployment that publishes no such groups is answered from the application's own
 * availability state instead.
 * </p>
 *
 * <p>
 * Only the status of each component is published. What a health indicator puts in its details can name a host or a
 * connection string, and this endpoint answers without credentials.
 * </p>
 *
 * <p>
 * Anything but a connector that can serve is answered with 503, since an orchestrator acts on the status code. The
 * declared return type carries the report itself, so the code is set on the response.
 * </p>
 */
@RestController("healthControllerV2")
@ConnectorV2Api
public class HealthControllerImpl implements HealthController {

    private static final String LIVENESS = "liveness";

    private static final String READINESS = "readiness";

    private static final String DATABASE = "database";

    /** The name the application's own health report gives the datasource. */
    private static final String DATABASE_INDICATOR = "db";

    /** Not one of Spring Boot's own statuses, but one an indicator may report and the contract treats as serving. */
    private static final Status DEGRADED = new Status("DEGRADED");

    private final ApplicationAvailability availability;

    private final HealthEndpoint healthEndpoint;

    private final HttpServletResponse response;

    public HealthControllerImpl(ApplicationAvailability availability, HealthEndpoint healthEndpoint,
            HttpServletResponse response) {
        this.availability = availability;
        this.healthEndpoint = healthEndpoint;
        this.response = response;
    }

    @Override
    public HealthInfo checkHealth() {
        HealthStatus liveness = liveness();
        HealthDescriptor readinessGroup = healthEndpoint.healthForPath(READINESS);
        HealthStatus database = databaseOf(readinessGroup);
        HealthStatus readiness = readiness(readinessGroup, () -> database);

        Map<String, HealthInfoComponent> components = new LinkedHashMap<>();
        components.put(LIVENESS, component(liveness));
        components.put(READINESS, component(readiness));
        components.put(DATABASE, component(database));

        HealthInfo info = new HealthInfo();
        info.setStatus(worstOf(liveness, worstOf(readiness, database)));
        info.setComponents(components);
        return answer(info);
    }

    @Override
    public HealthInfo checkHealthLiveness() {
        return probe(LIVENESS, liveness());
    }

    @Override
    public HealthInfo checkHealthReadiness() {
        return probe(READINESS, readiness(healthEndpoint.healthForPath(READINESS), this::database));
    }

    /** Whether the application is running. A broken application cannot recover, so it is replaced rather than kept. */
    private HealthStatus liveness() {
        HealthDescriptor group = healthEndpoint.healthForPath(LIVENESS);
        if (group != null) {
            return statusOf(group);
        }
        return availability.getLivenessState() == LivenessState.CORRECT ? HealthStatus.UP : HealthStatus.DOWN;
    }

    /** Whether requests can be served, which needs both the application and the database it depends on. */
    private HealthStatus readiness(HealthDescriptor group, Supplier<HealthStatus> database) {
        if (group != null) {
            return statusOf(group);
        }
        if (availability.getReadinessState() != ReadinessState.ACCEPTING_TRAFFIC) {
            return HealthStatus.OUT_OF_SERVICE;
        }
        return database.get();
    }

    /**
     * The database's status, taken from the readiness group when that group has already checked it. Asking the
     * indicator again would query the database twice per request, and wait for a connection twice while it is
     * unreachable. Called from code, the health endpoint always returns a group's components, whatever the group is
     * configured to show.
     */
    private HealthStatus databaseOf(HealthDescriptor readinessGroup) {
        if (readinessGroup instanceof CompositeHealthDescriptor composite && composite.getComponents() != null) {
            HealthDescriptor checked = composite.getComponents().get(DATABASE_INDICATOR);
            if (checked != null) {
                return statusOf(checked);
            }
        }
        return database();
    }

    private HealthStatus database() {
        return statusOf(healthEndpoint.healthForPath(DATABASE_INDICATOR));
    }

    /** One probe reported on its own, so an orchestrator asking only about it reads the same status either way. */
    private HealthInfo probe(String name, HealthStatus status) {
        HealthInfo info = new HealthInfo();
        info.setStatus(status);
        info.setComponents(Map.of(name, component(status)));
        return answer(info);
    }

    private static HealthInfoComponent component(HealthStatus status) {
        HealthInfoComponent component = new HealthInfoComponent();
        component.setStatus(status);
        return component;
    }

    /**
     * The reported status of one part of the application. A part this application does not report on is unknown rather
     * than well, since answering that it is up would state something this connector has not checked.
     */
    private static HealthStatus statusOf(HealthDescriptor health) {
        if (health == null) {
            return HealthStatus.UNKNOWN;
        }
        return switch (health.getStatus()) {
            case Status status when Status.UP.equals(status) -> HealthStatus.UP;
            case Status status when Status.DOWN.equals(status) -> HealthStatus.DOWN;
            case Status status when Status.OUT_OF_SERVICE.equals(status) -> HealthStatus.OUT_OF_SERVICE;
            case Status status when DEGRADED.equals(status) -> HealthStatus.DEGRADED;
            default -> HealthStatus.UNKNOWN;
        };
    }

    /** The status a caller has to act on when two parts disagree, which is whichever of them is the more serious. */
    private static HealthStatus worstOf(HealthStatus one, HealthStatus other) {
        return severity(one) <= severity(other) ? one : other;
    }

    private static int severity(HealthStatus status) {
        return switch (status) {
            case DOWN -> 0;
            case OUT_OF_SERVICE -> 1;
            case UNKNOWN -> 2;
            case DEGRADED -> 3;
            case UP -> 4;
        };
    }

    private HealthInfo answer(HealthInfo info) {
        if (info.getStatus() != HealthStatus.UP && info.getStatus() != HealthStatus.DEGRADED) {
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
        }
        return info;
    }
}
