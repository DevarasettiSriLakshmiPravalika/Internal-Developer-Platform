package com.forgeflow.api;

import com.forgeflow.github.GitHubService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@RestController
public class HealthController {

    private final JdbcTemplate jdbcTemplate;
    private final GitHubService gitHubService;
    private final HttpClient httpClient;

    @Value("${integrations.prometheus.url:}")
    private String prometheusUrl;

    @Value("${integrations.kubernetes.url:}")
    private String kubernetesUrl;

    @Value("${integrations.kubernetes.token:}")
    private String kubernetesToken;

    public HealthController(
            JdbcTemplate jdbcTemplate,
            GitHubService gitHubService) {
        this.jdbcTemplate = jdbcTemplate;
        this.gitHubService = gitHubService;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @GetMapping("/api/health")
    public ResponseEntity<HealthResponse> health() {

        String github = gitHubService.isConfigured()
                ? "Connected" : "Not connected";

        return ResponseEntity.ok(new HealthResponse(
                "UP",
                databaseStatus(),
                github,
                checkService(prometheusUrl, "/-/healthy", null),
                checkService(kubernetesUrl, "/readyz", kubernetesToken),
                "ForgeFlow API is running"
        ));
    }

    private String databaseStatus() {
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return "UP";
        } catch (RuntimeException e) {
            return "UNAVAILABLE";
        }
    }

    private String checkService(
            String baseUrl, String path, String token) {

        if (baseUrl == null || baseUrl.isBlank()) {
            return "NOT_CONFIGURED";
        }

        try {
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(
                            baseUrl.replaceAll("/+$", "") + path))
                    .timeout(Duration.ofSeconds(3))
                    .GET();

            if (token != null && !token.isBlank()) {
                request.header("Authorization", "Bearer " + token);
            }

            HttpResponse<Void> response = httpClient.send(
                    request.build(),
                    HttpResponse.BodyHandlers.discarding()
            );

            return response.statusCode() >= 200
                    && response.statusCode() < 300
                    ? "UP" : "DOWN";

        } catch (Exception e) {
            return "DOWN";
        }
    }

    public record HealthResponse(
            String status,
            String database,
            String github,
            String prometheus,
            String kubernetes,
            String message
    ) {}
}