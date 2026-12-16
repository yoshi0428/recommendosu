package com.recommendosu.shared;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared Jackson {@link ObjectMapper} configured for REST DTO serialization/deserialization.
 */
public final class JsonSupport {
    private JsonSupport() {}

    public static final ObjectMapper MAPPER = JsonMapper.builder()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .build();
}
