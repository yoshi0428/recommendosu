package com.recommendosu.backend.controller;

import com.recommendosu.backend.changelog.ChangelogService;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.HealthResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

/** Public operational and informational endpoints (health probe and changelog feed). */
@Tag(name = "System", description = "Health check and public changelog endpoints")
@RestController
public class SystemController {
    private final ChangelogService changelogService;

    /**
     * Creates the controller with the backing changelog reader.
     *
     * @param changelogService service that loads {@code catalog/changelog.json}
     */
    public SystemController(ChangelogService changelogService) {
        this.changelogService = changelogService;
    }

    /**
     * Liveness check used by Docker Compose and uptime monitoring.
     *
     * @return {@link HealthResponse} with {@code status = "ok"}
     */
    @Operation(summary = "Health check", description = "Returns a lightweight readiness response confirming the backend process is running.")
    @ApiResponse(responseCode = "200", description = "Service is healthy")
    @GetMapping("/health")
    public HealthResponse health() {
        return new HealthResponse("ok");
    }

    /**
     * Reads and returns changelog entries sorted newest-first by ISO date.
     *
     * @return ordered list of changelog entries (empty if the changelog file is absent)
     * @throws IOException if the changelog file cannot be read or parsed
     */
    @Operation(summary = "Get changelog", description = "Returns all changelog entries from catalog/changelog.json sorted newest-first.")
    @ApiResponse(responseCode = "200", description = "Changelog entries returned newest-first")
    @GetMapping("/api/v1/changelog")
    public List<ChangelogEntry> changelog() throws IOException {
        return changelogService.readChangelog();
    }
}
