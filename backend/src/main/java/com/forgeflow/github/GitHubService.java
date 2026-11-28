package com.forgeflow.github;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.Map;

/**
 * Integrates with the GitHub REST API to provision repositories and push generated files.
 * <p>
 * Account-aware: uses POST /user/repos for personal accounts and POST /orgs/{org}/repos
 * for GitHub organizations. The distinction is made by calling GET /orgs/{name} at startup
 * or on first use; if that returns 404 the value is treated as a personal account login.
 */
@Service
public class GitHubService {

    private static final Logger log = LoggerFactory.getLogger(GitHubService.class);
    private static final String GITHUB_API = "https://api.github.com";

    private final RestTemplate restTemplate;
    private final String githubToken;
    private final String githubOrg;

    /** Lazily-resolved: true = real org, false = personal account, null = not yet checked. */
    private Boolean isOrganization = null;

    public GitHubService(
            @Value("${integrations.github.token:}") String githubToken,
            @Value("${integrations.github.org:}") String githubOrg) {
        org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(10000);
        this.restTemplate = new RestTemplate(factory);
        this.githubToken = githubToken;
        this.githubOrg = githubOrg;
    }

    // ─── Public API ───────────────────────────────────────────────────────────

    public boolean isConfigured() {
        return githubToken != null && !githubToken.isBlank();
    }

    /**
     * Returns the GitHub username of the authenticated token owner via GET /user.
     */
    public String getAuthenticatedUserLogin() {
        if (!isConfigured()) return null;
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
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.warn("GitHub authentication failed: {}", e.getMessage());
            return "AUTH_FAILED";
        } catch (Exception e) {
            log.warn("GitHub API check failed: {}", e.getMessage());
            return "UNAVAILABLE";
        }
    }

    /**
     * Creates a new GitHub repository.
     * <p>
     * Uses POST /user/repos for personal accounts and POST /orgs/{org}/repos for organizations.
     * Returns the full HTML URL of the created repository, or throws a {@link GitHubProvisionException}
     * on any failure (auth, conflict, rate-limit, network).
     *
     * @throws GitHubProvisionException on any failure — never returns null.
     */
    public String createRepository(String repoName, String description, boolean isPrivate) {
        if (!isConfigured()) {
            throw new GitHubProvisionException("GitHub token is not configured — cannot create repository '" + repoName + "'");
        }

        String url = resolveCreateRepoUrl();
        log.info("Creating GitHub repository '{}' via {}", repoName, url);

        Map<String, Object> body = new HashMap<>();
        body.put("name", repoName);
        body.put("description", description != null ? description : "");
        body.put("private", isPrivate);
        body.put("auto_init", true);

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
            throw new GitHubProvisionException("GitHub API returned unexpected status " + response.getStatusCode() + " creating repo '" + repoName + "'");

        } catch (HttpClientErrorException.Unauthorized e) {
            throw new GitHubProvisionException("GitHub token is invalid or expired (401 Unauthorized) — verify GITHUB_TOKEN", e);
        } catch (HttpClientErrorException.Forbidden e) {
            throw new GitHubProvisionException("GitHub token lacks required permissions (403 Forbidden) — ensure the token has 'repo' scope", e);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() == HttpStatus.UNPROCESSABLE_ENTITY) {
                throw new GitHubProvisionException("Repository '" + repoName + "' already exists or name is invalid (422)", e);
            }
            if (e.getStatusCode().value() == 429) {
                throw new GitHubProvisionException("GitHub API rate limit exceeded — retry later", e);
            }
            throw new GitHubProvisionException("GitHub API error creating repo '" + repoName + "': " + e.getStatusCode() + " — " + e.getResponseBodyAsString(), e);
        } catch (GitHubProvisionException e) {
            throw e;
        } catch (Exception e) {
            throw new GitHubProvisionException("Network or unexpected error creating GitHub repo '" + repoName + "': " + e.getMessage(), e);
        }
    }

    /**
     * Creates or updates a file in the given GitHub repository via the Contents API.
     * Fetches the existing file's SHA first so an update (PUT) succeeds if the file already exists.
     *
     * @return true on success, false on any failure (errors are logged).
     */
    public boolean pushFile(String repoFullName, String filePath, String content, String commitMessage) {
        if (!isConfigured()) return false;

        // Fetch existing SHA so we can update rather than create if the file already exists
        String sha = fetchFileSha(repoFullName, filePath);

        String url = GITHUB_API + "/repos/" + repoFullName + "/contents/" + filePath;
        String encoded = java.util.Base64.getEncoder().encodeToString(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        Map<String, Object> body = new HashMap<>();
        body.put("message", commitMessage);
        body.put("content", encoded);
        if (sha != null) {
            body.put("sha", sha); // required for updates
        }

        try {
            restTemplate.exchange(url, HttpMethod.PUT, new HttpEntity<>(body, buildHeaders()), Map.class);
            log.debug("Pushed file '{}' to '{}'", filePath, repoFullName);
            return true;
        } catch (Exception e) {
            log.error("Failed to push file '{}' to '{}': {}", filePath, repoFullName, e.getMessage());
            return false;
        }
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    /**
     * Resolves whether {@link #githubOrg} is a real GitHub organization or a personal account login,
     * then returns the correct repository-creation endpoint.
     */
    private String resolveCreateRepoUrl() {
        if (githubOrg == null || githubOrg.isBlank()) {
            return GITHUB_API + "/user/repos";
        }
        if (isOrganization == null) {
            isOrganization = probeIsOrganization(githubOrg);
        }
        if (isOrganization) {
            log.debug("'{}' is a GitHub organization — using org repos endpoint", githubOrg);
            return GITHUB_API + "/orgs/" + githubOrg + "/repos";
        } else {
            log.debug("'{}' is a personal account — using user repos endpoint", githubOrg);
            return GITHUB_API + "/user/repos";
        }
    }

    /**
     * Calls GET /orgs/{name}. Returns true if the name is a real org, false if it is a personal account.
     */
    private boolean probeIsOrganization(String name) {
        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    GITHUB_API + "/orgs/" + name,
                    HttpMethod.GET,
                    new HttpEntity<>(buildHeaders()),
                    Map.class);
            boolean isOrg = response.getStatusCode().is2xxSuccessful();
            log.info("GitHub account '{}' probed as: {}", name, isOrg ? "organization" : "personal");
            return isOrg;
        } catch (HttpClientErrorException.NotFound e) {
            log.info("'{}' is not a GitHub organization — will use personal account endpoint", name);
            return false;
        } catch (Exception e) {
            log.warn("Could not probe GitHub org '{}': {} — defaulting to personal account endpoint", name, e.getMessage());
            return false;
        }
    }

    /**
     * Fetches the SHA of an existing file in a repo. Returns null if the file does not exist.
     */
    private String fetchFileSha(String repoFullName, String filePath) {
        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    GITHUB_API + "/repos/" + repoFullName + "/contents/" + filePath,
                    HttpMethod.GET,
                    new HttpEntity<>(buildHeaders()),
                    Map.class);
            if (response.getStatusCode() == HttpStatus.OK && response.getBody() != null) {
                return (String) response.getBody().get("sha");
            }
        } catch (HttpClientErrorException.NotFound e) {
            // File does not exist yet — first push, no SHA needed
        } catch (Exception e) {
            log.warn("Could not fetch SHA for '{}' in '{}': {}", filePath, repoFullName, e.getMessage());
        }
        return null;
    }

    private HttpHeaders buildHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(githubToken);
        headers.set("Accept", "application/vnd.github+json");
        headers.set("X-GitHub-Api-Version", "2022-11-28");
        return headers;
    }
}
