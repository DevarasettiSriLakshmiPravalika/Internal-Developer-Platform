package com.forgeflow.kubernetes;

public record KubernetesHealth(
        String status,
        String version,
        String masterUrl,
        String errorDetails
) {
    public static KubernetesHealth notConfigured(String reason) {
        return new KubernetesHealth("NOT_CONFIGURED", null, null, reason);
    }

    public static KubernetesHealth connected(String version, String masterUrl) {
        return new KubernetesHealth("UP", version, masterUrl, null);
    }

    public static KubernetesHealth authFailed(String masterUrl, String error) {
        return new KubernetesHealth("AUTH_FAILED", null, masterUrl, error);
    }

    public static KubernetesHealth certError(String masterUrl, String error) {
        return new KubernetesHealth("CERT_ERROR", null, masterUrl, error);
    }

    public static KubernetesHealth unavailable(String masterUrl, String error) {
        return new KubernetesHealth("DOWN", null, masterUrl, error);
    }

    public boolean isConnected() {
        return "UP".equalsIgnoreCase(status) || "Connected".equalsIgnoreCase(status);
    }
}
