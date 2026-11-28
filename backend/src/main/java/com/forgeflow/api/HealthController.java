package com.forgeflow.api;

import com.forgeflow.github.GitHubService;
import com.forgeflow.kubernetes.KubernetesHealth;
import com.forgeflow.kubernetes.KubernetesService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

@RestController
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);

    private final JdbcTemplate jdbcTemplate;
    private final GitHubService gitHubService;
    private final KubernetesService kubernetesService;
    private final HttpClient httpClient;

    @Value("${integrations.prometheus.url:http://prometheus:9090}")
    private String prometheusUrl;

    @Value("${integrations.argocd.url:}")
    private String argoCdUrl;

    public HealthController(
            JdbcTemplate jdbcTemplate,
            GitHubService gitHubService,
            KubernetesService kubernetesService) {
        this.jdbcTemplate = jdbcTemplate;
        this.gitHubService = gitHubService;
        this.kubernetesService = kubernetesService;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    @GetMapping("/api/health")
    public ResponseEntity<HealthResponse> health() {
        String database = databaseStatus();
        String github = gitHubService.checkHealth();
        String prometheus = checkService(prometheusUrl, "/-/healthy");
        
        KubernetesHealth k8sHealth = kubernetesService.checkHealth();
        String kubernetes = k8sHealth.status();
        String k8sVersion = k8sHealth.version();

        String argocd = checkArgoCd();

        return ResponseEntity.ok(new HealthResponse(
                "UP",
                database,
                github,
                prometheus,
                kubernetes,
                argocd,
                k8sVersion,
                "ForgeFlow API is running"
        ));
    }

    private String databaseStatus() {
        try {
            Integer result = jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            return (result != null && result == 1) ? "UP" : "UNAVAILABLE";
        } catch (Throwable e) {
            log.warn("Database health check failed: {}", e.getMessage());
            return "UNAVAILABLE";
        }
    }

    private String checkService(String baseUrl, String path) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "NOT_CONFIGURED";
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl.replaceAll("/+$", "") + path))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();

            HttpResponse<Void> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.discarding()
            );

            return (response.statusCode() >= 200 && response.statusCode() < 400)
                    ? "UP"
                    : "UNAVAILABLE";
        } catch (Throwable e) {
            return "UNAVAILABLE";
        }
    }

    private String checkArgoCd() {
        if (argoCdUrl == null || argoCdUrl.isBlank()) {
            // Check if ArgoCD CRD exists in cluster
            if (kubernetesService.isArgoCdInstalled()) {
                return "CRD_REGISTERED";
            }
            return "NOT_CONFIGURED";
        }

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(argoCdUrl.replaceAll("/+$", "") + "/api/version"))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();

            HttpResponse<Void> response = httpClient.send(
                    request,
                    HttpResponse.BodyHandlers.discarding()
            );

            return (response.statusCode() >= 200 && response.statusCode() < 400)
                    ? "Connected"
                    : "UNAVAILABLE";
        } catch (Throwable e) {
            return "UNAVAILABLE";
        }
    }

    public record HealthResponse(
            String status,
            String database,
            String github,
            String prometheus,
            String kubernetes,
            String argocd,
            String kubernetesVersion,
            String message
    ) {
        public HealthResponse(String status, String database, String github, String prometheus, String kubernetes, String message) {
            this(status, database, github, prometheus, kubernetes, "NOT_CONFIGURED", null, message);
        }

        public HealthResponse(String status, String database, String github, String message) {
            this(status, database, github, "DOWN", "DOWN", "NOT_CONFIGURED", null, message);
        }
    }
}
