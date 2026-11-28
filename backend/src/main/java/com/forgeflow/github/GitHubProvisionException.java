package com.forgeflow.github;

/**
 * Thrown when GitHub repository provisioning fails for any reason
 * (auth, permissions, name conflict, rate-limit, network).
 */
public class GitHubProvisionException extends RuntimeException {

    public GitHubProvisionException(String message) {
        super(message);
    }

    public GitHubProvisionException(String message, Throwable cause) {
        super(message, cause);
    }
}
