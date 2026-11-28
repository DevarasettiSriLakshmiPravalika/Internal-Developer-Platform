package com.forgeflow.github;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

/**
 * Integrates with the GitHub REST API to provision repositories and push generated files.
 */
@Service
public class GitHubService {

    private static final Logger log = LoggerFactory.getLogger(GitHubService.class);
    private static final String GITHUB_API = "https://api.github.com";

    private final RestTemplate restTemplate;
    private final String githubToken;
    private final String githubOrg;

    public GitHubService(
            @Value("${integrations.github.token:}") String githubToken,
            @Value("${integrations.github.org:}") String githubOrg) {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(5000);
        this.restTemplate = new RestTemplate(factory);
        this.githubToken = githubToken;
        this.githubOrg = githubOrg;
    }

    public boolean isConfigured() {
        return githubToken != null && !githubToken.isBlank();
    }

    public String checkHealth() {
        if (!isConfigured()) {
            return "NOT_CONFIGURED";
        }
        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    GITHUB_API + "/user",
                    HttpMethod.GET,
                    new HttpEntity<>(buildHeaders()),
                    Map.class);
            return response.getStatusCode().is2xxSuccessful() ? "Connected" : "UNAVAILABLE";
        } catch (org.springframework.web.client.HttpClientErrorException.Unauthorized |
                 org.springframework.web.client.HttpClientErrorException.Forbidden e) {
            log.warn("GitHub authentication failed: {}", e.getMessage());
            return "AUTH_FAILED";
        } catch (Exception e) {
            log.warn("GitHub API check failed: {}", e.getMessage());
            return "UNAVAILABLE";
        }
    }

    /**
     * Creates a new GitHub repository under the configured org or user.
     * @return the HTML URL of the created repository, or null if not configured.
     */
    public String createRepository(String repoName, String description, boolean isPrivate) {
        // Determine appropriate endpoint based on whether an organization is configured
        // If githubOrg is blank, we create under the authenticated user account.
        // The endpoint selection logic remains the same, but we now log the chosen owner for clarity.

        if (!isConfigured()) {
            log.warn("GitHub token not configured — skipping repo creation for '{}'", repoName);
            return null;
        }

        String url = githubOrg != null && !githubOrg.isBlank()
                ? GITHUB_API + "/orgs/" + githubOrg + "/repos"
                : GITHUB_API + "/user/repos";

        Map<String, Object> body = Map.of(
                "name", repoName,
                "description", description != null ? description : "",
                "private", isPrivate,
                "auto_init", true,
                "gitignore_template", "Java"
        );

        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    url, HttpMethod.POST,
                    new HttpEntity<>(body, buildHeaders()),
                    Map.class);

            if (response.getStatusCode() == HttpStatus.CREATED && response.getBody() != null) {
                String repoUrl = (String) response.getBody().get("html_url");
                log.info("Created GitHub repo: {}", repoUrl);
                return repoUrl;
            }
        } catch (Exception e) {
            log.error("Failed to create GitHub repository '{}': {}", repoName, e.getMessage());
        }
        return null;
    }

    /**
     * Creates or updates a file in the given GitHub repository via the Contents API.
     */
    public boolean pushFile(String repoFullName, String filePath, String content, String commitMessage) {
        if (!isConfigured()) return false;
        // Determine if the file already exists to include its SHA for updates
        String getUrl = GITHUB_API + "/repos/" + repoFullName + "/contents/" + filePath;
        String sha = null;
        try {
            ResponseEntity<Map> getResponse = restTemplate.exchange(
                    getUrl, HttpMethod.GET, new HttpEntity<>(buildHeaders()), Map.class);
            if (getResponse.getStatusCode() == HttpStatus.OK && getResponse.getBody() != null) {
                sha = (String) getResponse.getBody().get("sha");
            }
        } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
            // File does not exist yet – that's fine, we will create it
        } catch (Exception e) {
            log.error("Failed to check existing file '{}' in repo '{}': {}", filePath, repoFullName, e.getMessage());
            return false;
        }

        String url = GITHUB_API + "/repos/" + repoFullName + "/contents/" + filePath;
        String encoded = java.util.Base64.getEncoder().encodeToString(content.getBytes());
        java.util.Map<String, Object> body = new java.util.HashMap<>();
        body.put("message", commitMessage);
        body.put("content", encoded);
        if (sha != null) {
            body.put("sha", sha);
        }
        try {
            restTemplate.exchange(url, HttpMethod.PUT, new HttpEntity<>(body, buildHeaders()), Map.class);
            return true;
        } catch (Exception e) {
            log.error("Failed to push file '{}' to '{}': {}", filePath, repoFullName, e.getMessage());
            return false;
        }
    }
        if (!isConfigured()) return false;
        String url = GITHUB_API + "/repos/" + repoFullName + "/contents/" + filePath;

        String encoded = java.util.Base64.getEncoder().encodeToString(content.getBytes());
        Map<String, Object> body = Map.of(
                "message", commitMessage,
                "content", encoded
        );

        try {
            restTemplate.exchange(url, HttpMethod.PUT, new HttpEntity<>(body, buildHeaders()), Map.class);
            return true;
        } catch (Exception e) {
            log.error("Failed to push file '{}' to '{}': {}", filePath, repoFullName, e.getMessage());
            return false;
        }
    }

    /**
     * Retrieves the login name of the authenticated user.
     * @return the GitHub username, or null if unavailable.
     */
    public String getAuthenticatedUserLogin() {
        if (!isConfigured()) {
            return null;
        }
        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    GITHUB_API + "/user", HttpMethod.GET, new HttpEntity<>(buildHeaders()), Map.class);
            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                return (String) response.getBody().get("login");
            }
        } catch (Exception e) {
            log.warn("Failed to retrieve authenticated GitHub user login: {}", e.getMessage());
        }
        return null;
    }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(githubToken);
        headers.set("Accept", "application/vnd.github+json");
        return headers;
    }
}
