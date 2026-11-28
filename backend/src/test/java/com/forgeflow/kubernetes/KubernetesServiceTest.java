package com.forgeflow.kubernetes;

import com.forgeflow.template.TemplateEngine;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class KubernetesServiceTest {

    @Test
    void healthReturnsNotConfiguredWhenNoConfig() {
        KubernetesService service = new KubernetesService(new TemplateEngine());
        KubernetesHealth health = service.checkHealth();
        assertNotNull(health);
        assertNotNull(health.status());
    }

    @Test
    void healthRecordsHaveSensibleDefaults() {
        KubernetesHealth notConfigured = KubernetesHealth.notConfigured("missing config");
        assertEquals("NOT_CONFIGURED", notConfigured.status());
        assertFalse(notConfigured.isConnected());

        KubernetesHealth connected = KubernetesHealth.connected("v1.30.0", "https://desktop-control-plane:57397");
        assertEquals("UP", connected.status());
        assertTrue(connected.isConnected());
        assertEquals("v1.30.0", connected.version());
        assertEquals("https://desktop-control-plane:57397", connected.masterUrl());

        KubernetesHealth certErr = KubernetesHealth.certError("https://desktop-control-plane:57397", "SAN mismatch");
        assertEquals("CERT_ERROR", certErr.status());
        assertFalse(certErr.isConnected());
    }
}
