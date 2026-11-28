package com.forgeflow.deployment;

import com.forgeflow.audit.AuditService;
import com.forgeflow.deployment.Deployment.DeploymentStatus;
import com.forgeflow.kubernetes.KubernetesService;
import com.forgeflow.pipeline.PipelineRun;
import com.forgeflow.pipeline.PipelineRunRepository;
import com.forgeflow.service.ServiceEntity;
import com.forgeflow.service.ServiceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@Transactional
public class DeploymentService {

    private static final Logger log = LoggerFactory.getLogger(DeploymentService.class);

    private final DeploymentRepository deploymentRepository;
    private final ServiceRepository serviceRepository;
    private final PipelineRunRepository pipelineRunRepository;
    private final KubernetesService kubernetesService;
    private final AuditService auditService;

    public DeploymentService(
            DeploymentRepository deploymentRepository,
            ServiceRepository serviceRepository,
            PipelineRunRepository pipelineRunRepository,
            KubernetesService kubernetesService,
            AuditService auditService) {
        this.deploymentRepository = deploymentRepository;
        this.serviceRepository = serviceRepository;
        this.pipelineRunRepository = pipelineRunRepository;
        this.kubernetesService = kubernetesService;
        this.auditService = auditService;
    }

    public Deployment createAndTriggerDeployment(ServiceEntity service, String version, String environment,
                                                String imageTag, String notes, String deployedBy) {
        Deployment deployment = new Deployment(service, version, environment != null ? environment : "production", deployedBy);
        deployment.setImageTag(imageTag);
        deployment.setNotes(notes);
        deployment.setStatus(DeploymentStatus.PENDING);
        deployment = deploymentRepository.save(deployment);

        // Also create a pipeline run to track this deployment event
        PipelineRun run = new PipelineRun(service, UUID.randomUUID().toString().substring(0, 8));
        run.setStage("DEPLOY");
        run.setDockerImageTag(imageTag != null ? imageTag : (service.getName() + ":" + version));
        run.setStatus(PipelineRun.PipelineStatus.RUNNING);
        run.setDeploymentId(deployment.getId());
        pipelineRunRepository.save(run);

        auditService.log(deployedBy, "DEPLOYMENT_INITIATED", "deployment",
                service.getName() + ":" + version, "Initiated deployment v" + version + " to " + environment);

        // Execute async deployment to Kubernetes
        executeDeploymentAsync(deployment.getId(), run.getId());

        return deployment;
    }

    @Async
    public void executeDeploymentAsync(Long deploymentId, Long pipelineRunId) {
        Deployment deployment = deploymentRepository.findById(deploymentId).orElse(null);
        if (deployment == null) return;

        ServiceEntity service = deployment.getService();
        PipelineRun pipelineRun = pipelineRunId != null
                ? pipelineRunRepository.findById(pipelineRunId).orElse(null)
                : null;

        try {
            deployment.setStatus(DeploymentStatus.DEPLOYING);
            deploymentRepository.save(deployment);

            log.info("Executing Kubernetes deployment for '{}' v{}", service.getName(), deployment.getVersion());

            KubernetesService.DeploymentResult result = kubernetesService.deploy(
                    service, deployment.getVersion(), deployment.getImageTag());

            if (result.success()) {
                deployment.setStatus(result.status());
                deployment.setNotes(result.message());
                deploymentRepository.save(deployment);

                if (pipelineRun != null) {
                    if (result.status() == DeploymentStatus.DEPLOYED) {
                        pipelineRun.setStatus(PipelineRun.PipelineStatus.SUCCESS);
                        pipelineRun.setCompletedAt(Instant.now());
                    } else {
                        pipelineRun.setStatus(PipelineRun.PipelineStatus.RUNNING);
                    }
                    pipelineRunRepository.save(pipelineRun);
                }

                auditService.log(deployment.getDeployedBy(), "DEPLOYMENT_APPLIED", "deployment",
                        service.getName() + ":" + deployment.getVersion(),
                        "Workload applied to Kubernetes (" + result.status() + ")");

                // If currently progressing, schedule rollout verification
                if (result.status() == DeploymentStatus.DEPLOYING) {
                    checkRolloutAfterDelay(deployment.getId());
                }
            } else {
                deployment.setStatus(DeploymentStatus.FAILED);
                deployment.setNotes("Deployment failed: " + result.message());
                deploymentRepository.save(deployment);

                if (pipelineRun != null) {
                    pipelineRun.setStatus(PipelineRun.PipelineStatus.FAILED);
                    pipelineRun.setCompletedAt(Instant.now());
                    pipelineRunRepository.save(pipelineRun);
                }

                auditService.log(deployment.getDeployedBy(), "DEPLOYMENT_FAILED", "deployment",
                        service.getName() + ":" + deployment.getVersion(), result.message());
            }
        } catch (Exception e) {
            log.error("Deployment execution error for deployment #{}: {}", deploymentId, e.getMessage(), e);
            deployment.setStatus(DeploymentStatus.FAILED);
            deployment.setNotes("Internal execution error: " + e.getMessage());
            deploymentRepository.save(deployment);

            if (pipelineRun != null) {
                pipelineRun.setStatus(PipelineRun.PipelineStatus.FAILED);
                pipelineRun.setCompletedAt(Instant.now());
                pipelineRunRepository.save(pipelineRun);
            }
        }
    }

    @Async
    public void checkRolloutAfterDelay(Long deploymentId) {
        try {
            // Wait 5 seconds for pods to begin starting
            Thread.sleep(5000);
            syncDeployment(deploymentId);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    public Deployment syncDeployment(Long deploymentId) {
        Deployment deployment = deploymentRepository.findById(deploymentId).orElse(null);
        if (deployment == null) return null;

        ServiceEntity service = deployment.getService();
        String namespace = service.getNamespace() != null ? service.getNamespace() : "default";

        DeploymentStatus currentClusterStatus = kubernetesService.checkRolloutStatus(
                namespace, service.getName(), service.getReplicas());

        String podFailure = kubernetesService.getPodFailure(namespace, service.getName());
        if (podFailure != null) {
            // Registry publication may still be running after the manifests were applied.
            // Let Kubernetes retry pulls while CI publishes, then make a persistent failure terminal.
            boolean timedOut = deployment.getCreatedAt() != null
                    && deployment.getCreatedAt().isBefore(Instant.now().minusSeconds(300));
            deployment.setNotes("Kubernetes pod issue: " + podFailure + (timedOut ? " (image unavailable after 5 minutes)" : " (waiting for image publication; retrying)"));
            if (timedOut) {
                deployment.setStatus(DeploymentStatus.FAILED);
                pipelineRunRepository.findFirstByDeploymentId(deploymentId).ifPresent(run -> {
                    run.setStatus(PipelineRun.PipelineStatus.FAILED);
                    run.setCompletedAt(Instant.now());
                    pipelineRunRepository.save(run);
                });
            } else {
                deployment.setStatus(DeploymentStatus.DEPLOYING);
            }
            deploymentRepository.save(deployment);
        } else if (currentClusterStatus != DeploymentStatus.UNKNOWN) {
            deployment.setStatus(currentClusterStatus);
            if (currentClusterStatus == DeploymentStatus.DEPLOYED) {
                deployment.setNotes("Rollout complete: all replicas healthy in Kubernetes");
                pipelineRunRepository.findFirstByDeploymentId(deploymentId).ifPresent(run -> {
                    run.setStatus(PipelineRun.PipelineStatus.SUCCESS);
                    run.setCompletedAt(Instant.now());
                    pipelineRunRepository.save(run);
                });
            }
            deploymentRepository.save(deployment);
        }

        return deployment;
    }

    @Scheduled(fixedDelay = 30000)
    public void syncAllActiveDeployments() {
        List<Deployment> activeDeployments = deploymentRepository.findAll().stream()
                .filter(d -> d.getStatus() == DeploymentStatus.DEPLOYING || d.getStatus() == DeploymentStatus.PENDING)
                .toList();

        for (Deployment d : activeDeployments) {
            try {
                syncDeployment(d.getId());
            } catch (Exception e) {
                log.debug("Could not sync deployment #{}: {}", d.getId(), e.getMessage());
            }
        }
    }

    public int syncAll() {
        List<Deployment> all = deploymentRepository.findAll();
        int updated = 0;
        for (Deployment d : all) {
            try {
                DeploymentStatus before = d.getStatus();
                syncDeployment(d.getId());
                if (before != d.getStatus()) {
                    updated++;
                }
            } catch (Exception ignored) {
            }
        }
        return updated;
    }
}
