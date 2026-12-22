package com.recommendosu.backend.preset;

import com.recommendosu.backend.auth.CurrentPlayer;
import com.recommendosu.backend.web.ApiHttpException;
import com.recommendosu.backend.web.OpenApiConfig;
import com.recommendosu.shared.dto.BotPresetDeleteResponse;
import com.recommendosu.shared.dto.BotPresetRequest;
import com.recommendosu.shared.dto.BotPresetResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Authenticated web endpoints for managing server-persisted filter presets synced with linked Discord accounts. */
@Tag(name = "Presets", description = "Authenticated web endpoints for saved filter presets synced with Discord")
@SecurityRequirement(name = OpenApiConfig.SECURITY_SESSION_COOKIE)
@RestController
@RequestMapping("/api/v1")
public class PresetController {
    private final PlayerPresetRepository playerPresets;

    public PresetController(PlayerPresetRepository playerPresets) {
        this.playerPresets = playerPresets;
    }

    @Operation(summary = "List saved presets", description = "Returns all saved filter presets for the authenticated player (synced with linked Discord accounts).")
    @GetMapping("/presets")
    public List<BotPresetResponse> listPresets(@CurrentPlayer long playerId) {
        return playerPresets == null ? List.of() : playerPresets.listPresets(playerId);
    }

    @Operation(summary = "Save filter preset", description = "Creates or overwrites a named filter preset for the authenticated player.")
    @PutMapping("/presets")
    public BotPresetResponse savePreset(@CurrentPlayer long playerId, @RequestBody BotPresetRequest body) {
        if (playerPresets == null) {
            throw new ApiHttpException(HttpStatus.SERVICE_UNAVAILABLE, "Preset storage is not configured.");
        }
        if (body == null) {
            throw new ApiHttpException(HttpStatus.BAD_REQUEST, "Preset body is required.");
        }
        return playerPresets.savePreset(playerId, body.name(), body.settings());
    }

    @Operation(summary = "Delete filter preset", description = "Deletes a saved filter preset by name (case-insensitive) for the authenticated player.")
    @DeleteMapping("/presets/{name}")
    public BotPresetDeleteResponse deletePreset(
            @CurrentPlayer long playerId,
            @PathVariable("name") String name
    ) {
        if (playerPresets == null) {
            return new BotPresetDeleteResponse(false);
        }
        return new BotPresetDeleteResponse(playerPresets.deletePreset(playerId, name));
    }
}
