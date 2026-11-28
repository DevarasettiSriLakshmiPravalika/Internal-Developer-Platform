package com.forgeflow.kubernetes;

import com.forgeflow.deployment.Deployment.DeploymentStatus;
import com.forgeflow.service.ServiceEntity;
import com.forgeflow.template.TemplateEngine;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.VersionInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.ByteArrayInputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class KubernetesService {

    private static final Logger log = LoggerFactory.getLogger(KubernetesService.class);

    private final TemplateEngine templateEngine;

    @Value("${integrations.kubernetes.url:}")
    private String configuredApiUrl;

    @Value("${KUBECONFIG:}")
    private String envKubeconfig;

    @Value("${integrations.kubernetes.connection-timeout-ms:3000}")
    private int connectionTimeoutMs;

    @Value("${integrations.kubernetes.request-timeout-ms:5000}")
    private int requestTimeoutMs;

    private final AtomicReference<KubernetesClient> clientRef = new AtomicReference<>();
    private final AtomicReference<String> lastConfigFingerprint = new AtomicReference<>();

    public KubernetesService(TemplateEngine templateEngine) {
        this.templateEngine = templateEngine;
    }

    public synchronized KubernetesClient getClient() {
        String fingerprint = (configuredApiUrl != null ? configuredApiUrl : "") + "|" + (envKubeconfig != null ? envKubeconfig : "");
        if (clientRef.get() != null && fingerprint.equals(lastConfigFingerprint.get())) {
            return clientRef.get();
        }

        try {
            Config config = buildConfig();
            if (config == null) {
                return null;
            }

            KubernetesClient oldClient = clientRef.get();
            if (oldClient != null) {
                try {
                    oldClient.close();
                } catch (Exception ignored) {
                }
            }

            KubernetesClient newClient = new KubernetesClientBuilder()
                    .withConfig(config)
                    .build();

            clientRef.set(newClient);
            lastConfigFingerprint.set(fingerprint);
            log.info("Initialized Kubernetes client with master URL: {}", config.getMasterUrl());
            return newClient;
        } catch (Exception e) {
            log.error("Failed to initialize Kubernetes client: {}", e.getMessage(), e);
            return null;
        }
    }

    private Config buildConfig() {
        Config config = null;

        String kubeconfigPath = (envKubeconfig != null && !envKubeconfig.isBlank())
                ? envKubeconfig
                : System.getenv("KUBECONFIG");

        if (kubeconfigPath != null && !kubeconfigPath.isBlank()) {
            Path path = Path.of(kubeconfigPath);
            if (Files.isReadable(path)) {
                try {
                    String yaml = Files.readString(path);
                    config = Config.fromKubeconfig(yaml);
                    log.info("Loaded kubeconfig from: {}", path);
                } catch (Exception e) {
                    log.warn("Failed reading kubeconfig from {}: {}", path, e.getMessage());
                }
            }
        }

        if (config == null) {
            try {
                config = Config.autoConfigure(null);
            } catch (Exception e) {
                log.debug("Auto-configuration for Kubernetes client failed: {}", e.getMessage());
            }
        }

        if (config == null) {
            config = new ConfigBuilder().build();
        }

        String targetUrl = (configuredApiUrl != null && !configuredApiUrl.isBlank())
                ? configuredApiUrl
                : System.getenv("KUBERNETES_API_URL");

        if (targetUrl != null && !targetUrl.isBlank()) {
            config.setMasterUrl(targetUrl);
        }

        config.setConnectionTimeout(connectionTimeoutMs);
        config.setRequestTimeout(requestTimeoutMs);

        return config;
    }

    public KubernetesHealth checkHealth() {
        try {
            KubernetesClient client = getClient();
            if (client == null) {
                return KubernetesHealth.notConfigured("No valid kubeconfig or Kubernetes API URL found");
            }

            String masterUrl = client.getConfiguration().getMasterUrl();
            VersionInfo version = client.getKubernetesVersion();
            if (version != null) {
                String versionString = version.getGitVersion();
                return KubernetesHealth.connected(versionString, masterUrl);
            }

            return KubernetesHealth.unavailable(masterUrl, "No version info returned from API server");
        } catch (Throwable e) {
            return classifyError(e);
        }
    }

    private KubernetesHealth classifyError(Throwable e) {
        String masterUrl = clientRef.get() != null
                ? clientRef.get().getConfiguration().getMasterUrl()
                : configuredApiUrl;

        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }

        String msg = root.getMessage() != null ? root.getMessage() : e.getMessage();

        if (root instanceof SSLPeerUnverifiedException || (msg != null && msg.contains("not verified"))) {
            return KubernetesHealth.certError(masterUrl, "Hostname not verified against certificate SAN: " + msg);
        }
        if (root instanceof SSLHandshakeException || (msg != null && msg.contains("PKIX"))) {
            return KubernetesHealth.certError(masterUrl, "TLS handshake failed: " + msg);
        }
        if (root instanceof KubernetesClientException kce && (kce.getCode() == 401 || kce.getCode() == 403)) {
            return KubernetesHealth.authFailed(masterUrl, "Authentication/Authorization rejected (HTTP " + kce.getCode() + "): " + msg);
        }
        if (root instanceof UnknownHostException) {
            return KubernetesHealth.unavailable(masterUrl, "Cannot resolve Kubernetes host: " + msg);
        }
        if (root instanceof ConnectException || root instanceof SocketTimeoutException || (msg != null && msg.contains("Network is unreachable"))) {
            return KubernetesHealth.unavailable(masterUrl, "Network unreachable / connection refused to " + masterUrl + " (" + msg + ")");
        }

        return KubernetesHealth.unavailable(masterUrl, "Kubernetes communication error: " + msg);
    }

    public DeploymentResult deploy(ServiceEntity service, String version, String imageTag) {
        KubernetesClient client = getClient();
        if (client == null) {
            return new DeploymentResult(false, DeploymentStatus.FAILED, "Kubernetes client not configured");
        }

        String namespace = service.getNamespace() != null && !service.getNamespace().isBlank()
                ? service.getNamespace()
                : "default";
        String serviceName = service.getName();
        String fullImage = (imageTag != null && !imageTag.isBlank())
                ? imageTag
                : (service.getDockerImage() != null ? service.getDockerImage() + ":" + version : serviceName + ":" + version);
        int port = service.getPort() > 0 ? service.getPort() : 8080;
        int replicas = service.getReplicas() > 0 ? service.getReplicas() : 1;

        try {
            // 1. Ensure namespace exists
            ensureNamespace(client, namespace);

            // 2. Generate and apply Deployment manifest
            String deploymentYaml = templateEngine.generateKubernetesDeployment(
                    serviceName, fullImage, namespace, port, replicas);

            client.load(new ByteArrayInputStream(deploymentYaml.getBytes(StandardCharsets.UTF_8)))
                    .inNamespace(namespace)
                    .serverSideApply();

            log.info("Applied Kubernetes Deployment for '{}/{}' (image: {})", namespace, serviceName, fullImage);

            // 3. Generate and apply Service manifest
            String serviceYaml = templateEngine.generateKubernetesService(
                    serviceName, namespace, port);

            client.load(new ByteArrayInputStream(serviceYaml.getBytes(StandardCharsets.UTF_8)))
                    .inNamespace(namespace)
                    .serverSideApply();

            log.info("Applied Kubernetes Service for '{}/{}' (port: {})", namespace, serviceName, port);

            // 4. Check initial rollout state
            DeploymentStatus status = checkRolloutStatus(namespace, serviceName, replicas);
            return new DeploymentResult(true, status, "Manifests applied successfully to namespace '" + namespace + "'");
        } catch (Exception e) {
            log.error("Failed to deploy service '{}/{}' to Kubernetes: {}", namespace, serviceName, e.getMessage(), e);
            return new DeploymentResult(false, DeploymentStatus.FAILED, "Kubernetes deployment error: " + e.getMessage());
        }
    }

    private void ensureNamespace(KubernetesClient client, String namespace) {
        if ("default".equalsIgnoreCase(namespace)) {
            return;
        }
        try {
            if (client.namespaces().withName(namespace).get() == null) {
                client.namespaces().resource(
                        new NamespaceBuilder()
                                .withNewMetadata()
                                .withName(namespace)
                                .addToLabels("managed-by", "forgeflow")
                                .endMetadata()
                                .build()
                ).serverSideApply();
                log.info("Created Kubernetes namespace '{}'", namespace);
            }
        } catch (Exception e) {
            log.warn("Could not ensure namespace '{}': {}", namespace, e.getMessage());
        }
    }

    public DeploymentStatus checkRolloutStatus(String namespace, String serviceName, int desiredReplicas) {
        KubernetesClient client = getClient();
        if (client == null) {
            return DeploymentStatus.UNKNOWN;
        }

        try {
            io.fabric8.kubernetes.api.model.apps.Deployment k8sDep =
                    client.apps().deployments().inNamespace(namespace).withName(serviceName).get();

            if (k8sDep == null) {
                return DeploymentStatus.PENDING;
            }

            var status = k8sDep.getStatus();
            if (status == null) {
                return DeploymentStatus.DEPLOYING;
            }

            int targetReplicas = desiredReplicas;
            if (k8sDep.getSpec() != null && k8sDep.getSpec().getReplicas() != null) {
                targetReplicas = k8sDep.getSpec().getReplicas();
            }

            int ready = status.getReadyReplicas() != null ? status.getReadyReplicas() : 0;
            int updated = status.getUpdatedReplicas() != null ? status.getUpdatedReplicas() : 0;
            int available = status.getAvailableReplicas() != null ? status.getAvailableReplicas() : 0;

            // Check if any condition indicates failure
            if (status.getConditions() != null) {
                for (var condition : status.getConditions()) {
                    if ("Progressing".equals(condition.getType()) && "False".equals(condition.getStatus())) {
                        log.warn("Deployment '{}/{}' progress failed: {}", namespace, serviceName, condition.getMessage());
                        return DeploymentStatus.FAILED;
                    }
                    if ("ReplicaFailure".equals(condition.getType()) && "True".equals(condition.getStatus())) {
                        log.warn("Deployment '{}/{}' replica failure: {}", namespace, serviceName, condition.getMessage());
                        return DeploymentStatus.FAILED;
                    }
                }
            }

            if (ready >= targetReplicas && available >= targetReplicas && targetReplicas > 0) {
                return DeploymentStatus.DEPLOYED;
            }

            return DeploymentStatus.DEPLOYING;
        } catch (Exception e) {
            log.warn("Failed checking rollout status for '{}/{}': {}", namespace, serviceName, e.getMessage());
            return DeploymentStatus.UNKNOWN;
        }
    }

    /** Returns the image/runtime failure reported by a workload pod, if one is already known. */
    public String getPodFailure(String namespace, String serviceName) {
        KubernetesClient client = getClient();
        if (client == null) return null;
        try {
            var pods = client.pods().inNamespace(namespace).withLabel("app", serviceName).list().getItems();
            for (var pod : pods) {
                if (pod.getStatus() == null || pod.getStatus().getContainerStatuses() == null) continue;
                for (var container : pod.getStatus().getContainerStatuses()) {
                    var waiting = container.getState() != null ? container.getState().getWaiting() : null;
                    if (waiting != null && waiting.getReason() != null) {
                        String reason = waiting.getReason();
                        if (reason.contains("ImagePull") || reason.equals("ErrImageNeverPull")
                                || reason.equals("CreateContainerConfigError") || reason.equals("CrashLoopBackOff")
                                || reason.equals("RunContainerError") || reason.equals("CreateContainerError")) {
                            return reason + (waiting.getMessage() != null ? ": " + waiting.getMessage() : "") + " (pod " + pod.getMetadata().getName() + ")";
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Could not inspect pod failures for '{}/{}': {}", namespace, serviceName, e.getMessage());
        }
        return null;
    }

    public boolean deleteWorkload(String namespace, String serviceName) {
        KubernetesClient client = getClient();
        if (client == null) return false;

        try {
            client.apps().deployments().inNamespace(namespace).withName(serviceName).delete();
            client.services().inNamespace(namespace).withName(serviceName).delete();
            log.info("Deleted Kubernetes workload for '{}/{}'", namespace, serviceName);
            return true;
        } catch (Exception e) {
            log.warn("Failed deleting workload for '{}/{}': {}", namespace, serviceName, e.getMessage());
            return false;
        }
    }

    public boolean isArgoCdInstalled() {
        KubernetesClient client = getClient();
        if (client == null) return false;

        try {
            return client.apiextensions().v1()
                    .customResourceDefinitions()
                    .withName("applications.argoproj.io")
                    .get() != null;
        } catch (Exception e) {
            log.debug("ArgoCD CRD check returned: {}", e.getMessage());
            return false;
        }
    }

    public record DeploymentResult(boolean success, DeploymentStatus status, String message) {}
}
