package com.forgeflow.service;

import com.forgeflow.audit.AuditService;
import com.forgeflow.deployment.DeploymentRepository;
import com.forgeflow.deployment.DeploymentService;
import com.forgeflow.github.GitHubProvisionException;
import com.forgeflow.github.GitHubService;
import com.forgeflow.kubernetes.KubernetesService;
import com.forgeflow.pipeline.PipelineRun;
import com.forgeflow.pipeline.PipelineRunRepository;
import com.forgeflow.template.TemplateEngine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Central orchestrator: creates a service record, provisions the GitHub repo,
 * generates all artifacts, and triggers a pipeline run.
 */
@Service
@Transactional
public class ServiceProvisioningService {

    private static final Logger log = LoggerFactory.getLogger(ServiceProvisioningService.class);

    private final ServiceRepository serviceRepository;
    private final DeploymentRepository deploymentRepository;
    private final DeploymentService deploymentService;
    private final PipelineRunRepository pipelineRunRepository;
    private final TemplateEngine templateEngine;
    private final GitHubService gitHubService;
    private final KubernetesService kubernetesService;
    private final AuditService auditService;

    @Value("${integrations.dockerhub.username:forgeflow}")
    private String dockerHubUsername;

    @Value("${integrations.github.org:}")
    private String githubOrg;

    public ServiceProvisioningService(
            ServiceRepository serviceRepository,
            DeploymentRepository deploymentRepository,
            DeploymentService deploymentService,
            PipelineRunRepository pipelineRunRepository,
            TemplateEngine templateEngine,
            GitHubService gitHubService,
            KubernetesService kubernetesService,
            AuditService auditService) {
        this.serviceRepository = serviceRepository;
        this.deploymentRepository = deploymentRepository;
        this.deploymentService = deploymentService;
        this.pipelineRunRepository = pipelineRunRepository;
        this.templateEngine = templateEngine;
        this.gitHubService = gitHubService;
        this.kubernetesService = kubernetesService;
        this.auditService = auditService;
    }

    // ─── Create / Provision ───────────────────────────────────────────────────

    /**
     * Create a service record and start async provisioning.
     */
    public ServiceDtos.ServiceResponse provision(ServiceDtos.CreateServiceRequest request, String ownerEmail) {
        if (serviceRepository.existsByName(request.name())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "A service named '" + request.name() + "' already exists");
        }

        String namespace = request.namespace() != null ? request.namespace() : "default";
        int port      = request.port()     != null ? request.port()     : 8080;
        int replicas  = request.replicas() != null ? request.replicas() : 2;

        ServiceEntity entity = new ServiceEntity(
                request.name(), request.description(), request.language(),
                request.framework(), ownerEmail, namespace, port, replicas);
        entity = serviceRepository.save(entity);

        auditService.log(ownerEmail, "SERVICE_CREATED", "service", entity.getName(),
                "Created service: " + entity.getName() + " (" + entity.getLanguage() + ")");

        provisionAsync(entity.getId(), ownerEmail);
        return toResponse(entity);
    }

    @Async
    public void provisionAsync(Long serviceId, String ownerEmail) {
        ServiceEntity entity = serviceRepository.findById(serviceId).orElseThrow();
        entity.setStatus(ServiceEntity.ServiceStatus.PROVISIONING);
        serviceRepository.save(entity);

        try {
            if (dockerHubUsername == null || dockerHubUsername.isBlank()) {
                throw new IllegalStateException("Docker Hub image owner is not configured; set DOCKERHUB_USERNAME to the account that owns the published images");
            }
            String repoName = entity.getName();

            // ── 1. Resolve the real repo owner ────────────────────────────────
            // If GITHUB_ORG is set we use it. Otherwise fall back to the
            // authenticated user's login (never the fabricated "forgeflow" string).
            String owner = resolveGitHubOwner();

            // ── 2. Create GitHub repository ───────────────────────────────────
            String repoFullName;
            if (gitHubService.isConfigured()) {
                // createRepository() throws GitHubProvisionException on failure — never returns null
                String repoUrl = gitHubService.createRepository(repoName, entity.getDescription(), true);
                entity.setGithubRepoUrl(repoUrl);
                repoFullName = owner + "/" + repoName;
                entity.setGithubRepoName(repoFullName);
                log.info("GitHub repo created: {} → {}", repoFullName, repoUrl);
            } else {
                // GitHub not configured — record as local-only, continue provisioning
                repoFullName = null;
                entity.setGithubRepoName(null);
                entity.setGithubRepoUrl(null);
                log.warn("GitHub not configured — service '{}' will be local-only", repoName);
            }

            String dockerImage = dockerHubUsername + "/" + repoName;
            entity.setDockerImage(dockerImage);
            serviceRepository.save(entity);

            // ── 3. Push generated files ───────────────────────────────────────
            if (repoFullName != null && gitHubService.isConfigured()) {
                List<String> failures = pushGeneratedFiles(entity, repoFullName, dockerImage);
                if (!failures.isEmpty()) {
                    throw new GitHubProvisionException(
                            "Failed to push the following files to '" + repoFullName + "': " + failures);
                }
            }

            // ── 4. Pipeline run record ────────────────────────────────────────
            PipelineRun run = new PipelineRun(entity, UUID.randomUUID().toString().substring(0, 8));
            run.setStage("PROVISION");
            run.setDockerImageTag(dockerImage + ":latest");
            run.setStatus(PipelineRun.PipelineStatus.SUCCESS);
            run.setCompletedAt(Instant.now());
            pipelineRunRepository.save(run);

            // ── 5. Mark service ACTIVE ────────────────────────────────────────
            entity.setStatus(ServiceEntity.ServiceStatus.ACTIVE);
            serviceRepository.save(entity);

            // ── 6. Trigger initial Kubernetes deployment ──────────────────────
            deploymentService.createAndTriggerDeployment(
                    entity, "1.0.0", "production",
                    dockerImage + ":latest",
                    "Initial deployment provisioned via ForgeFlow",
                    ownerEmail);

            auditService.log(ownerEmail, "SERVICE_PROVISIONED", "service", entity.getName(),
                    "Service provisioned; repo=" + entity.getGithubRepoUrl());
            log.info("Service '{}' provisioned successfully", entity.getName());

        } catch (Exception e) {
            log.error("Provisioning failed for service {}: {}", serviceId, e.getMessage(), e);
            entity.setStatus(ServiceEntity.ServiceStatus.FAILED);
            serviceRepository.save(entity);
            auditService.log(ownerEmail, "SERVICE_PROVISION_FAILED", "service", entity.getName(), e.getMessage());
        }
    }

    // ─── File push ───────────────────────────────────────────────────────────

    /**
     * Pushes all required generated files to the GitHub repository.
     * Checks every return value and collects failures.
     *
     * @return list of file paths that failed to push (empty = all succeeded).
     */
    private List<String> pushGeneratedFiles(ServiceEntity entity, String repoFullName, String dockerImage) {
        String name     = entity.getName();
        int    port     = entity.getPort();
        int    replicas = entity.getReplicas();
        List<String> failures = new ArrayList<>();

        templateEngine.generateApplicationFiles(entity.getLanguage(), name, port).forEach((path, content) ->
                push(failures, repoFullName, path, content, "chore: add runnable application source (generated by ForgeFlow)"));

        push(failures, repoFullName, ".dockerignore",
                ".git\n.github\nhelm\nk8s\ntarget\nnode_modules\n.env\n", "chore: add Docker build exclusions");

        push(failures, repoFullName, "Dockerfile",
                templateEngine.generateDockerfile(entity.getLanguage(), entity.getFramework(), port),
                "chore: add Dockerfile (generated by ForgeFlow)");

        push(failures, repoFullName, "k8s/deployment.yaml",
                templateEngine.generateKubernetesDeployment(name, dockerImage + ":latest",
                        entity.getNamespace(), port, replicas),
                "chore: add Kubernetes Deployment manifest");

        push(failures, repoFullName, "k8s/service.yaml",
                templateEngine.generateKubernetesService(name, entity.getNamespace(), port),
                "chore: add Kubernetes Service manifest");

        push(failures, repoFullName, "k8s/ingress.yaml",
                templateEngine.generateKubernetesIngress(name, entity.getNamespace(), name + ".forgeflow.io"),
                "chore: add Kubernetes Ingress manifest");

        push(failures, repoFullName, "helm/" + name + "/Chart.yaml",
                templateEngine.generateHelmChart(name, entity.getDescription()),
                "chore: add Helm Chart.yaml");

        push(failures, repoFullName, "helm/" + name + "/values.yaml",
                templateEngine.generateHelmValues(name, dockerImage, port, replicas),
                "chore: add Helm values.yaml");

        push(failures, repoFullName, ".github/workflows/ci-cd.yml",
                templateEngine.generateGithubActionsWorkflow(name, entity.getLanguage(), dockerHubUsername),
                "ci: add GitHub Actions CI/CD pipeline");

        push(failures, repoFullName, "Jenkinsfile",
                templateEngine.generateJenkinsfile(name, dockerHubUsername),
                "ci: add Jenkinsfile");

        return failures;
    }

    /** Wraps pushFile and records path in failures list when it returns false. */
    private void push(List<String> failures, String repoFullName, String path, String content, String msg) {
        if (!gitHubService.pushFile(repoFullName, path, content, msg)) {
            failures.add(path);
        }
    }

    // ─── Owner resolution ─────────────────────────────────────────────────────

    /**
     * Returns the GitHub account name to use as the repository owner.
     * <ul>
     *   <li>If GITHUB_ORG is set (and non-blank), returns it directly.</li>
     *   <li>Otherwise resolves the authenticated user's login via GET /user.</li>
     *   <li>Falls back to "unknown" only if the token cannot authenticate.</li>
     * </ul>
     */
    private String resolveGitHubOwner() {
        if (githubOrg != null && !githubOrg.isBlank()) {
            return githubOrg;
        }
        if (gitHubService.isConfigured()) {
            String login = gitHubService.getAuthenticatedUserLogin();
            if (login != null && !login.isBlank()) {
                return login;
            }
        }
        log.warn("Could not resolve GitHub owner — repo full name will use 'unknown'");
        return "unknown";
    }

    // ─── Queries ─────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Page<ServiceDtos.ServiceResponse> list(Pageable pageable) {
        return serviceRepository.findAll(pageable).map(this::toResponse);
    }

    @Transactional(readOnly = true)
    public ServiceDtos.ServiceResponse getById(Long id) {
        return toResponse(serviceRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Service not found")));
    }

    public void deleteService(Long id, String actorEmail) {
        ServiceEntity entity = serviceRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Service not found"));

        try {
            kubernetesService.deleteWorkload(entity.getNamespace(), entity.getName());
        } catch (Exception e) {
            log.warn("Could not delete Kubernetes workload for {}: {}", entity.getName(), e.getMessage());
        }

        serviceRepository.delete(entity);
        auditService.log(actorEmail, "SERVICE_DELETED", "service", entity.getName(),
                "Service deleted: " + entity.getName());
    }

    // ─── Mapping ─────────────────────────────────────────────────────────────

    private ServiceDtos.ServiceResponse toResponse(ServiceEntity e) {
        return new ServiceDtos.ServiceResponse(
                e.getId(), e.getName(), e.getDescription(), e.getLanguage(), e.getFramework(),
                e.getOwnerEmail(), e.getGithubRepoUrl(), e.getGithubRepoName(), e.getDockerImage(),
                e.getStatus().name(), e.getNamespace(), e.getPort(), e.getReplicas(),
                e.getCreatedAt().toString(), e.getUpdatedAt().toString());
    }
}
