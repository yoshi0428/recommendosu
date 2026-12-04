package com.recommendosu.backend;

import com.recommendosu.backend.config.RecommendOsuProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Spring Boot 3.5 entrypoint for the recommendosu Java 25 backend.
 */
@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(RecommendOsuProperties.class)
public class RecommendOsuApplication {
    public static void main(String[] args) {
        SpringApplication.run(RecommendOsuApplication.class, args);
    }
}
