package com.recommendosu.backend.web;

import com.recommendosu.backend.changelog.ChangelogService;
import com.recommendosu.shared.dto.ChangelogEntry;
import com.recommendosu.shared.dto.HealthResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.List;

@RestController
public class SystemController {
    private final ChangelogService changelogService;

    public SystemController(ChangelogService changelogService) {
        this.changelogService = changelogService;
    }

    @GetMapping("/health")
    public HealthResponse health() {
        return new HealthResponse("ok");
    }

    @GetMapping("/api/v1/changelog")
    public List<ChangelogEntry> changelog() throws IOException {
        return changelogService.readChangelog();
    }
}
