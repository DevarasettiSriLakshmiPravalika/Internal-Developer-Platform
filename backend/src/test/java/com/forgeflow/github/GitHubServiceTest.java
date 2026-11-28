package com.forgeflow.github;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for GitHubService.
 * Uses a mocked RestTemplate so no real HTTP calls are made.
 */
@ExtendWith(MockitoExtension.class)
class GitHubServiceTest {

    private RestTemplate restTemplate;

    // ── Helper: build a service with an injected mock RestTemplate ────────────

    private GitHubService buildService(String token, String org) {
        GitHubService svc = new GitHubService(token, org);
        // Replace the internally-created RestTemplate with our mock
        restTemplate = mock(RestTemplate.class);
        ReflectionTestUtils.setField(svc, "restTemplate", restTemplate);
        return svc;
    }

    // ── 1. Personal account repo creation ────────────────────────────────────

    @Test
    @DisplayName("createRepository – personal account uses /user/repos")
    void createRepo_personalAccount_usesUserEndpoint() {
        GitHubService svc = buildService("token-abc", ""); // blank org → personal

        // Probe: GET /orgs/{org} won't be called because org is blank
        Map<String, Object> responseBody = Map.of("html_url", "https://github.com/octocat/my-svc");
        ResponseEntity<Map> created = new ResponseEntity<>(responseBody, HttpStatus.CREATED);

        when(restTemplate.exchange(
                eq("https://api.github.com/user/repos"),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenReturn(created);

        String url = svc.createRepository("my-svc", "desc", true);
        assertThat(url).isEqualTo("https://github.com/octocat/my-svc");
    }

    // ── 2. Organization account repo creation ────────────────────────────────

    @Test
    @DisplayName("createRepository – organization uses /orgs/{org}/repos")
    void createRepo_organization_usesOrgEndpoint() {
        GitHubService svc = buildService("token-abc", "my-org");

        // Org probe: GET /orgs/my-org → 200
        ResponseEntity<Map> orgResp = new ResponseEntity<>(Map.of("login", "my-org"), HttpStatus.OK);
        when(restTemplate.exchange(
                eq("https://api.github.com/orgs/my-org"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenReturn(orgResp);

        Map<String, Object> responseBody = Map.of("html_url", "https://github.com/my-org/my-svc");
        ResponseEntity<Map> created = new ResponseEntity<>(responseBody, HttpStatus.CREATED);
        when(restTemplate.exchange(
                eq("https://api.github.com/orgs/my-org/repos"),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenReturn(created);

        String url = svc.createRepository("my-svc", "desc", true);
        assertThat(url).isEqualTo("https://github.com/my-org/my-svc");
    }

    // ── 3. Personal account when GITHUB_ORG is a user login (not an org) ─────

    @Test
    @DisplayName("createRepository – GITHUB_ORG set but probes as personal account, uses /user/repos")
    void createRepo_orgValueIsPersonalLogin_usesUserEndpoint() {
        GitHubService svc = buildService("token-abc", "suyash-5613");

        // Org probe returns 404 → personal account
        when(restTemplate.exchange(
                eq("https://api.github.com/orgs/suyash-5613"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        Map<String, Object> responseBody = Map.of("html_url", "https://github.com/suyash-5613/my-svc");
        ResponseEntity<Map> created = new ResponseEntity<>(responseBody, HttpStatus.CREATED);
        when(restTemplate.exchange(
                eq("https://api.github.com/user/repos"),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenReturn(created);

        String url = svc.createRepository("my-svc", "desc", true);
        assertThat(url).isEqualTo("https://github.com/suyash-5613/my-svc");
    }

    // ── 4. Authentication failure (401) ───────────────────────────────────────

    @Test
    @DisplayName("createRepository – 401 Unauthorized throws GitHubProvisionException")
    void createRepo_unauthorized_throwsProvisionException() {
        GitHubService svc = buildService("bad-token", "");

        when(restTemplate.exchange(
                eq("https://api.github.com/user/repos"),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenThrow(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized",
                HttpHeaders.EMPTY, null, null));

        assertThatThrownBy(() -> svc.createRepository("repo", "desc", false))
                .isInstanceOf(GitHubProvisionException.class)
                .hasMessageContaining("401");
    }

    // ── 5. Repository name conflict (422) ─────────────────────────────────────

    @Test
    @DisplayName("createRepository – 422 Unprocessable Entity (name conflict) throws GitHubProvisionException")
    void createRepo_nameConflict_throwsProvisionException() {
        GitHubService svc = buildService("token", "");

        when(restTemplate.exchange(
                eq("https://api.github.com/user/repos"),
                eq(HttpMethod.POST),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenThrow(HttpClientErrorException.create(HttpStatus.UNPROCESSABLE_ENTITY, "Unprocessable Entity",
                HttpHeaders.EMPTY, null, null));

        assertThatThrownBy(() -> svc.createRepository("dup-repo", "desc", false))
                .isInstanceOf(GitHubProvisionException.class)
                .hasMessageContaining("dup-repo");
    }

    // ── 6. No token → throws immediately ─────────────────────────────────────

    @Test
    @DisplayName("createRepository – no token throws GitHubProvisionException without calling API")
    void createRepo_noToken_throwsImmediately() {
        GitHubService svc = buildService("", "");
        assertThatThrownBy(() -> svc.createRepository("repo", "desc", false))
                .isInstanceOf(GitHubProvisionException.class)
                .hasMessageContaining("not configured");
        verifyNoInteractions(restTemplate);
    }

    // ── 7. pushFile – success (new file, no SHA) ──────────────────────────────

    @Test
    @DisplayName("pushFile – new file, no SHA: returns true")
    void pushFile_newFile_returnsTrue() {
        GitHubService svc = buildService("token", "");

        // GET existing file → 404 (file doesn't exist)
        when(restTemplate.exchange(
                contains("/contents/Dockerfile"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found",
                HttpHeaders.EMPTY, null, null));

        // PUT new file → 201
        ResponseEntity<Map> putResp = new ResponseEntity<>(Map.of(), HttpStatus.CREATED);
        when(restTemplate.exchange(
                contains("/contents/Dockerfile"),
                eq(HttpMethod.PUT),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenReturn(putResp);

        boolean result = svc.pushFile("owner/repo", "Dockerfile", "FROM openjdk:21", "chore: add Dockerfile");
        assertThat(result).isTrue();
    }

    // ── 8. pushFile – update existing file (SHA included) ────────────────────

    @Test
    @DisplayName("pushFile – existing file: fetches SHA and includes it in PUT")
    void pushFile_existingFile_includesSha() {
        GitHubService svc = buildService("token", "");

        // GET returns existing SHA
        Map<String, Object> existing = Map.of("sha", "abc123def456");
        when(restTemplate.exchange(
                contains("/contents/Dockerfile"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenReturn(new ResponseEntity<>(existing, HttpStatus.OK));

        // PUT should succeed
        when(restTemplate.exchange(
                contains("/contents/Dockerfile"),
                eq(HttpMethod.PUT),
                argThat(entity -> {
                    // Verify SHA is included in request body
                    @SuppressWarnings("unchecked")
                    Map<String, Object> body = (Map<String, Object>) ((HttpEntity<?>) entity).getBody();
                    return body != null && "abc123def456".equals(body.get("sha"));
                }),
                eq(Map.class)
        )).thenReturn(new ResponseEntity<>(Map.of(), HttpStatus.OK));

        boolean result = svc.pushFile("owner/repo", "Dockerfile", "FROM openjdk:21", "chore: update Dockerfile");
        assertThat(result).isTrue();
    }

    // ── 9. pushFile – network failure returns false (no exception propagated) ─

    @Test
    @DisplayName("pushFile – PUT failure returns false without throwing")
    void pushFile_putFails_returnsFalse() {
        GitHubService svc = buildService("token", "");

        // GET returns 404 (new file)
        when(restTemplate.exchange(
                contains("/contents/README.md"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found",
                HttpHeaders.EMPTY, null, null));

        // PUT throws network error
        when(restTemplate.exchange(
                contains("/contents/README.md"),
                eq(HttpMethod.PUT),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenThrow(new org.springframework.web.client.ResourceAccessException("connection refused"));

        boolean result = svc.pushFile("owner/repo", "README.md", "# Readme", "docs: add README");
        assertThat(result).isFalse();
    }

    // ── 10. getAuthenticatedUserLogin ─────────────────────────────────────────

    @Test
    @DisplayName("getAuthenticatedUserLogin – returns login from /user response")
    void getAuthenticatedUserLogin_success() {
        GitHubService svc = buildService("token", "");

        when(restTemplate.exchange(
                eq("https://api.github.com/user"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(Map.class)
        )).thenReturn(new ResponseEntity<>(Map.of("login", "suyash-5613"), HttpStatus.OK));

        assertThat(svc.getAuthenticatedUserLogin()).isEqualTo("suyash-5613");
    }

    @Test
    @DisplayName("getAuthenticatedUserLogin – returns null when not configured")
    void getAuthenticatedUserLogin_notConfigured_returnsNull() {
        GitHubService svc = buildService("", "");
        assertThat(svc.getAuthenticatedUserLogin()).isNull();
        verifyNoInteractions(restTemplate);
    }
}
