package io.github.qhung13.asep.codedelivery;

import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.FORBIDDEN;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@RestController
@ConditionalOnProperty(name = "asep.workflow-dashboard.enabled", havingValue = "true")
final class WorkflowDashboardController {
    private final WorkflowDashboard workflow;
    private final WorkflowDashboardSettings settings;

    WorkflowDashboardController(WorkflowDashboard workflow, WorkflowDashboardSettings settings) {
        this.workflow = workflow;
        this.settings = settings;
    }

    @GetMapping("/api/vnext/workflows/{run}")
    ResponseEntity<WorkflowDashboard.View> read(@AuthenticationPrincipal Jwt identity, @PathVariable String run) {
        if (!settings.owner(identity)) throw new ResponseStatusException(FORBIDDEN);
        if (!settings.runId().toString().equals(run)) throw new ResponseStatusException(NOT_FOUND);
        var view = workflow.read(UUID.fromString(run), settings.operationId())
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(view);
    }
}
