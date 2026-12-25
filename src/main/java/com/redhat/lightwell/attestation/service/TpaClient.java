package com.redhat.lightwell.attestation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Client for resolving SBOM deep links via the TPA (Trusted Profile Analyzer) API.
 *
 * <p>Uses the {@code tpa-cli} Keycloak client (client_credentials grant) to authenticate
 * with TPA, then searches for an SBOM by its CycloneDX serialNumber UUID to obtain the
 * TPA-assigned ID for constructing a direct deep link.
 */
@ApplicationScoped
public class TpaClient {

    private static final Logger LOG = Logger.getLogger(TpaClient.class);

    @ConfigProperty(name = "attestation-viewer.tpa.api-url", defaultValue = "")
    Optional<String> tpaApiUrl;

    @ConfigProperty(name = "attestation-viewer.tpa.ui-url", defaultValue = "")
    Optional<String> tpaUiUrl;

    @ConfigProperty(name = "attestation-viewer.tpa.keycloak-url", defaultValue = "")
    Optional<String> keycloakUrl;

    @ConfigProperty(name = "attestation-viewer.tpa.client-id", defaultValue = "tpa-cli")
    String clientId;

    @ConfigProperty(name = "attestation-viewer.tpa.client-secret", defaultValue = "")
    Optional<String> clientSecret;

    @Inject
    ObjectMapper mapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private volatile String cachedToken;
    private volatile Instant tokenExpiry = Instant.EPOCH;

    /**
     * Resolves a TPA deep link URL for an SBOM identified by its CycloneDX serialNumber.
     *
     * @param serialNumber the CycloneDX serialNumber (e.g. {@code "urn:uuid:d5564311-..."})
     * @return the full TPA UI URL (e.g. {@code "https://tpa.example.com/sboms/urn:uuid:01a2acaf-..."}),
     *         or null if not configured or SBOM not found in TPA
     */
    public String resolveSbomLink(String serialNumber) {
        if (tpaApiUrl.isEmpty() || tpaApiUrl.get().isBlank()
                || tpaUiUrl.isEmpty() || tpaUiUrl.get().isBlank()
                || clientSecret.isEmpty() || clientSecret.get().isBlank()) {
            return null;
        }

        try {
            String token = getToken();
            if (token == null) return null;

            // Use contains (~) on document_id with the serialNumber — avoids depending
            // on the "/1" version suffix that TPA appends to the CycloneDX serialNumber.
            String filter = "document_id~" + serialNumber;

            String searchUrl = tpaApiUrl.get() + "/api/v3/sbom?q=" + URLEncoder.encode(filter, StandardCharsets.UTF_8);
            LOG.infof("[tpa] Searching for SBOM by document_id: %s", serialNumber);

            var request = HttpRequest.newBuilder()
                    .uri(URI.create(searchUrl))
                    .header("Authorization", "Bearer " + token)
                    .header("Accept", "application/json")
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();

            var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                LOG.warnf("[tpa] Search returned %d: %s", response.statusCode(), response.body());
                return null;
            }

            var root = mapper.readTree(response.body());
            var items = root.has("items") ? root.get("items") : root;
            if (items.isArray() && !items.isEmpty()) {
                String tpaId = items.get(0).get("id").asText();
                String link = tpaUiUrl.get() + "/sboms/" + URLEncoder.encode(tpaId, StandardCharsets.UTF_8);
                LOG.infof("[tpa] Resolved SBOM link: %s -> %s", serialNumber, tpaId);
                return link;
            }

            LOG.infof("[tpa] SBOM not found in TPA for serialNumber %s", serialNumber);
            return null;

        } catch (Exception e) {
            LOG.warnf("[tpa] Failed to resolve SBOM link: %s", e.getMessage());
            return null;
        }
    }

    private String getToken() throws Exception {
        if (cachedToken != null && Instant.now().isBefore(tokenExpiry)) {
            return cachedToken;
        }

        if (keycloakUrl.isEmpty() || keycloakUrl.get().isBlank()) return null;

        String tokenUrl = keycloakUrl.get() + "/protocol/openid-connect/token";
        String body = "grant_type=client_credentials"
                + "&client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode(clientSecret.get(), StandardCharsets.UTF_8);

        var request = HttpRequest.newBuilder()
                .uri(URI.create(tokenUrl))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            LOG.errorf("[tpa] Token request failed: %d %s", response.statusCode(), response.body());
            return null;
        }

        var tokenResponse = mapper.readTree(response.body());
        cachedToken = tokenResponse.get("access_token").asText();
        int expiresIn = tokenResponse.has("expires_in") ? tokenResponse.get("expires_in").asInt() : 300;
        tokenExpiry = Instant.now().plusSeconds(expiresIn - 30);

        LOG.info("[tpa] Acquired access token");
        return cachedToken;
    }
}
