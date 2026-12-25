package com.redhat.lightwell.attestation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.redhat.lightwell.attestation.model.*;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.*;

/**
 * Orchestrates attestation retrieval and verification for container images.
 *
 * <h3>Attestation retrieval (registry-based)</h3>
 *
 * <p>Attestation payloads are fetched directly from the OCI registry — no cosign CLI needed
 * for reading. The flow for each image is:
 * <ol>
 *   <li>Fetch the attestation index at the {@code sha256-<digest>} tag via
 *       {@link OciRegistryClient#getReferrers}</li>
 *   <li>For each referrer with a {@code dev.sigstore.bundle.predicateType} annotation
 *       (excluding cosign signatures), fetch the bundle manifest and its layer blob</li>
 *   <li>Parse the sigstore bundle JSON: extract the DSSE envelope payload (base64-decoded
 *       in-toto statement) and the Fulcio signing certificate from
 *       {@code verificationMaterial.certificate.rawBytes} via {@link CertificateParser}</li>
 * </ol>
 *
 * <h3>Signature verification (cosign-based)</h3>
 *
 * <p>Cryptographic verification is a separate, on-demand operation triggered by the user.
 * {@link #verifyAttestation} delegates to {@link CosignRunner#verifyAttestation}, which
 * shells out to the cosign CLI to:
 * <ul>
 *   <li>Verify the DSSE signature against the Fulcio certificate</li>
 *   <li>Check the certificate chain against the TUF-provided root of trust</li>
 *   <li>Confirm the signing event exists in the Rekor transparency log</li>
 * </ul>
 */
@ApplicationScoped
public class AttestationService {

    private static final Logger LOG = Logger.getLogger(AttestationService.class);

    @Inject
    OciRegistryClient registryClient;

    @Inject
    CosignRunner cosignRunner;

    @Inject
    ObjectMapper mapper;

    @ConfigProperty(name = "attestation-viewer.registry.host")
    String registryHost;

    public List<ImageInfo> getAllImages() throws Exception {
        var repos = registryClient.listRepositories();
        var images = new ArrayList<ImageInfo>();
        for (String repo : repos) {
            images.add(registryClient.getImageTags(repo));
        }
        return images;
    }

    public List<ReferrerInfo> getReferrers(String repository, String digest) throws Exception {
        return registryClient.getReferrers(repository, digest);
    }

    /**
     * Fetches and decodes all attestations for an image directly from the OCI registry.
     *
     * <p>Includes cosign signature referrers ({@code sigstore.dev/cosign/sign}) since they
     * are signatures, not attestations. For each attestation bundle, extracts the in-toto
     * statement payload and the signer identity from the embedded Fulcio certificate.
     *
     * <p>The returned attestations have {@code verified=false} — use
     * {@link #verifyAttestation} for cryptographic verification.
     */
    public List<AttestationDetail> getAllAttestations(String repository, String digest) {
        try {
            var referrers = registryClient.getReferrers(repository, digest);
            var details = new ArrayList<AttestationDetail>();
            int index = 0;

            for (var ref : referrers) {
                String predType = ref.annotations() != null
                        ? ref.annotations().getOrDefault("dev.sigstore.bundle.predicateType", "")
                        : "";
                if (predType.isEmpty()) continue;

                try {
                    var detail = fetchAttestationFromBundle(repository, ref, index);
                    if (detail != null) {
                        details.add(detail);
                        index++;
                    }
                } catch (Exception e) {
                    LOG.warnf("[attestation] Failed to fetch bundle for %s: %s", ref.digest(), e.getMessage());
                }
            }

            LOG.infof("[attestation] Fetched %d attestations for %s@%s", details.size(), repository, digest);
            return details;
        } catch (Exception e) {
            LOG.errorf(e, "[attestation] Error fetching attestations for %s@%s", repository, digest);
            return List.of();
        }
    }

    /**
     * Cryptographically verifies attestations of a given predicate type using cosign.
     * Runs {@code cosign verify-attestation} as a subprocess, which checks the signature,
     * certificate chain (via TUF root), and Rekor transparency log entry.
     */
    public VerificationResult verifyAttestation(String repository, String digest, String predicateType) {
        String imageRef = registryHost + "/" + repository + "@" + digest;
        return cosignRunner.verifyAttestation(imageRef, predicateType);
    }

    public VerificationResult verifySignature(String repository, String digest) {
        String imageRef = registryHost + "/" + repository + "@" + digest;
        return cosignRunner.verifySignature(imageRef);
    }

    public List<AttestationDetail> getSlsaProvenance(String repository, String digest) {
        return getAllAttestations(repository, digest).stream()
                .filter(d -> d.summary().predicateType().contains("slsa.dev/provenance"))
                .toList();
    }

    public List<AttestationDetail> getDependencySignatures(String repository, String digest) {
        return getAllAttestations(repository, digest).stream()
                .filter(d -> d.summary().predicateType().contains("dependency-signatures"))
                .toList();
    }

    public List<AttestationDetail> getSbomAttestations(String repository, String digest) {
        return getAllAttestations(repository, digest).stream()
                .filter(d -> d.summary().predicateType().contains("cyclonedx.org/bom")
                          || d.summary().predicateType().contains("spdx.dev/Document"))
                .toList();
    }

    /**
     * Fetches a single attestation from its sigstore bundle in the registry.
     *
     * <p>Steps: fetch the bundle manifest -> find the sigstore bundle layer ->
     * download the blob -> parse the DSSE envelope payload and Fulcio certificate.
     */
    private AttestationDetail fetchAttestationFromBundle(String repository, ReferrerInfo ref, int index) throws Exception {
        var manifest = registryClient.getManifestContent(repository, ref.digest());
        if (manifest == null || !manifest.has("layers")) return null;

        for (var layer : manifest.get("layers")) {
            String layerDigest = layer.has("digest") ? layer.get("digest").asText() : "";
            String layerMediaType = layer.has("mediaType") ? layer.get("mediaType").asText() : "";

            if (layerDigest.isEmpty()) continue;
            if (!layerMediaType.contains("sigstore.bundle")) continue;

            byte[] blob = registryClient.getBlob(repository, layerDigest);
            var bundle = mapper.readTree(blob);

            if (bundle.has("dsseEnvelope")) {
                var signerInfo = CertificateParser.extractSignerFromBundle(bundle);
                return parseDsseEnvelope(bundle.get("dsseEnvelope"), ref, index, signerInfo);
            }
        }

        return null;
    }

    private AttestationDetail parseDsseEnvelope(JsonNode envelope, ReferrerInfo ref, int index,
                                                VerificationResult signerInfo) throws Exception {
        if (!envelope.has("payload")) return null;

        byte[] payloadBytes = Base64.getDecoder().decode(envelope.get("payload").asText());
        var statement = mapper.readTree(payloadBytes);

        String predicateType;
        if (statement.has("predicateType")) {
            predicateType = statement.get("predicateType").asText();
        } else if (ref.annotations() != null) {
            predicateType = ref.annotations().getOrDefault("dev.sigstore.bundle.predicateType", "unknown");
        } else {
            predicateType = "unknown";
        }
        JsonNode predicate = statement.has("predicate")
                ? statement.get("predicate") : mapper.createObjectNode();

        String signer = signerInfo != null && signerInfo.certificateIdentity() != null
                ? signerInfo.certificateIdentity() : "unknown";
        String date = ref.annotations() != null
                ? ref.annotations().getOrDefault("org.opencontainers.image.created", "") : "";
        String buildType = null;

        if (predicateType.contains("slsa.dev/provenance")) {
            if (predicate.has("buildType")) {
                buildType = predicate.get("buildType").asText();
            }
            JsonNode meta = predicate.get("metadata");
            if (meta != null) {
                if (meta.has("buildFinishedOn")) date = meta.get("buildFinishedOn").asText();
                else if (meta.has("buildStartedOn")) date = meta.get("buildStartedOn").asText();
            }
        } else if (predicateType.contains("dependency-signatures")) {
            JsonNode meta = predicate.get("metadata");
            if (meta != null && meta.has("timestamp")) {
                date = meta.get("timestamp").asText();
            }
        } else if (predicateType.contains("cyclonedx.org/bom") || predicateType.contains("spdx.dev/Document")) {
            JsonNode meta = predicate.get("metadata");
            if (meta != null && meta.has("timestamp")) {
                date = meta.get("timestamp").asText();
            }
            JsonNode component = meta != null ? meta.get("component") : null;
            if (component != null && component.has("name")) {
                buildType = component.get("name").asText();
            }
            // Compute SHA256 of the SBOM predicate for TPA deep-linking
            try {
                byte[] predicateBytes = mapper.writeValueAsBytes(predicate);
                var digest = java.security.MessageDigest.getInstance("SHA-256");
                byte[] hash = digest.digest(predicateBytes);
                String hex = java.util.HexFormat.of().formatHex(hash);
                ((com.fasterxml.jackson.databind.node.ObjectNode) statement)
                        .put("_sbomSha256", hex);
            } catch (Exception e) {
                LOG.debugf("[attestation] Failed to compute SBOM SHA256: %s", e.getMessage());
            }
        }

        var verification = signerInfo != null ? signerInfo : VerificationResult.pending();
        var summary = new AttestationSummary(index, predicateType, date, signer, buildType, verification);
        return new AttestationDetail(summary, statement);
    }

    public JsonNode getReferrerManifest(String repository, String referrerDigest) throws Exception {
        return registryClient.getManifestContent(repository, referrerDigest);
    }

    /**
     * Fetches and decodes the payload of a specific referrer for the JSON tree inspector.
     * If the blob is a sigstore bundle, extracts the in-toto statement from the DSSE envelope.
     */
    public JsonNode getReferrerPayload(String repository, String referrerDigest) throws Exception {
        var manifest = registryClient.getManifestContent(repository, referrerDigest);
        if (manifest == null || !manifest.has("layers")) return null;

        for (var layer : manifest.get("layers")) {
            String layerDigest = layer.has("digest") ? layer.get("digest").asText() : "";
            if (layerDigest.isEmpty()) continue;

            byte[] blob = registryClient.getBlob(repository, layerDigest);
            try {
                var bundle = mapper.readTree(blob);
                if (bundle.has("dsseEnvelope")) {
                    byte[] payloadBytes = Base64.getDecoder().decode(
                            bundle.get("dsseEnvelope").get("payload").asText());
                    return mapper.readTree(payloadBytes);
                }
                return bundle;
            } catch (Exception e) {
                LOG.debugf("[attestation] Layer %s is not parseable JSON", layerDigest);
            }
        }

        return null;
    }
}
