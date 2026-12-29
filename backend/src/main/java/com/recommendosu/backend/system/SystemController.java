package com.recommendosu.backend.system;

import com.recommendosu.backend.catalog.CatalogMetadataService;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.HealthResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

/** Public health probe and changelog endpoints. */
@Tag(name = "System")
@RestController
public class SystemController {
    private final ChangelogService changelogService;
    private final CatalogMetadataService catalogMetadata;

    public SystemController(ChangelogService changelogService) {
        this(changelogService, null);
    }

    @Autowired
    public SystemController(ChangelogService changelogService, CatalogMetadataService catalogMetadata) {
        this.changelogService = changelogService;
        this.catalogMetadata = catalogMetadata;
    }

    @Operation(summary = "Health check")
    @GetMapping("/health")
    public HealthResponse health() {
        return new HealthResponse("ok", catalogMetadata != null ? catalogMetadata.statusSyncedAt() : null);
    }

    @Operation(summary = "Get changelog")
    @GetMapping("/api/v1/changelog")
    public List<ChangelogEntry> changelog() throws IOException {
        return changelogService.readChangelog();
    }
}
