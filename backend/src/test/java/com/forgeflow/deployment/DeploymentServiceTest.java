package com.forgeflow.deployment;

import com.forgeflow.audit.AuditService;
import com.forgeflow.deployment.Deployment.DeploymentStatus;
import com.forgeflow.kubernetes.KubernetesService;
import com.forgeflow.pipeline.PipelineRunRepository;
import com.forgeflow.service.ServiceEntity;
import com.forgeflow.service.ServiceRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DeploymentServiceTest {

    private DeploymentRepository deploymentRepository;
    private ServiceRepository serviceRepository;
    private PipelineRunRepository pipelineRunRepository;
    private KubernetesService kubernetesService;
    private AuditService auditService;
    private DeploymentService deploymentService;

    @BeforeEach
    void setup() {
        deploymentRepository = mock(DeploymentRepository.class);
        serviceRepository = mock(ServiceRepository.class);
        pipelineRunRepository = mock(PipelineRunRepository.class);
        kubernetesService = mock(KubernetesService.class);
        auditService = mock(AuditService.class);

        deploymentService = new DeploymentService(
                deploymentRepository,
                serviceRepository,
                pipelineRunRepository,
                kubernetesService,
                auditService
        );
    }

    @Test
    void createAndTriggerDeploymentSetsPendingAndInvokesKubernetes() {
        ServiceEntity service = new ServiceEntity("payments", "Payments API", "java", "spring", "dev@forgeflow.io", "default", 8080, 2);
        
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(invocation -> {
            Deployment d = invocation.getArgument(0);
            return d;
        });

        Deployment deployment = deploymentService.createAndTriggerDeployment(
                service, "1.0.0", "production", "payments:1.0.0", "Release 1", "alice@forgeflow.io");

        assertNotNull(deployment);
        assertEquals(DeploymentStatus.PENDING, deployment.getStatus());
        assertEquals("1.0.0", deployment.getVersion());
        assertEquals("production", deployment.getEnvironment());
        verify(deploymentRepository, atLeastOnce()).save(any(Deployment.class));
        verify(pipelineRunRepository, atLeastOnce()).save(any());
    }

    @Test
    void executeDeploymentMarksFailedWhenKubernetesFails() {
        ServiceEntity service = new ServiceEntity("payments", "Payments API", "java", "spring", "dev@forgeflow.io", "default", 8080, 2);
        Deployment deployment = new Deployment(service, "1.0.0", "production", "alice@forgeflow.io");

        when(deploymentRepository.findById(1L)).thenReturn(Optional.of(deployment));
        when(deploymentRepository.save(any(Deployment.class))).thenReturn(deployment);
        when(kubernetesService.deploy(any(), any(), any()))
                .thenReturn(new KubernetesService.DeploymentResult(false, DeploymentStatus.FAILED, "Cluster unreachable"));

        deploymentService.executeDeploymentAsync(1L, null);

        assertEquals(DeploymentStatus.FAILED, deployment.getStatus());
        assertTrue(deployment.getNotes().contains("Cluster unreachable"));
    }

    @Test
    void statusEnumMappingPreservesLegacyValues() {
        assertEquals(DeploymentStatus.DEPLOYED, DeploymentStatus.fromString("RUNNING"));
        assertEquals(DeploymentStatus.FAILED, DeploymentStatus.fromString("ROLLED_BACK"));
        assertEquals(DeploymentStatus.BUILDING, DeploymentStatus.fromString("BUILDING"));
        assertEquals(DeploymentStatus.DEPLOYING, DeploymentStatus.fromString("DEPLOYING"));
        assertEquals(DeploymentStatus.DEPLOYED, DeploymentStatus.fromString("DEPLOYED"));
        assertEquals(DeploymentStatus.UNKNOWN, DeploymentStatus.fromString("INVALID_STATUS"));
    }
}
