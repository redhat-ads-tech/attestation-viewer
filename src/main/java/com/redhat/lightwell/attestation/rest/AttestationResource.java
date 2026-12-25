package com.redhat.lightwell.attestation.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.redhat.lightwell.attestation.model.*;
import com.redhat.lightwell.attestation.service.AttestationService;
import com.redhat.lightwell.attestation.service.CosignRunner;
import com.redhat.lightwell.attestation.service.TpaClient;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;

/**
 * REST API for browsing container images, their OCI attestations, and verifying signatures.
 *
 * <p>All image repositories use the {@code oci/} prefix in the registry (e.g. {@code oci/wire-transfer-audit}).
 * Path parameters use the short name (e.g. {@code wire-transfer-audit}); the prefix is added internally.
 *
 * <p>Digests in path parameters are the hex portion only (without the {@code sha256:} prefix).
 *
 * <h3>Endpoints overview</h3>
 * <ul>
 *   <li>{@code GET /api/images} — list all image repositories and their tags</li>
 *   <li>{@code GET /api/referrers/{repo}/{digest}} — list OCI referrers (attestations + signatures)</li>
 *   <li>{@code GET /api/attestations/{repo}/{digest}} — decoded attestation payloads with signer metadata</li>
 *   <li>{@code POST /api/verify/{repo}/{digest}?type=...} — cryptographic signature verification via cosign</li>
 *   <li>{@code GET /api/referrers/{repo}/{digest}/payload/{referrerDigest}} — raw payload of a specific referrer</li>
 *   <li>{@code GET /api/config} — frontend configuration (Rekor UI URL)</li>
 * </ul>
 */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
public class AttestationResource {

    private static final Logger LOG = Logger.getLogger(AttestationResource.class);

    @Inject
    AttestationService attestationService;

    @Inject
    CosignRunner cosignRunner;

    @Inject
    TpaClient tpaClient;

    /** Lists all image repositories in the configured OCI registry with their tags. */
    @GET
    @Path("/images")
    public List<ImageInfo> listImages() throws Exception {
        return attestationService.getAllImages();
    }

    /** Returns tags for a specific repository. */
    @GET
    @Path("/images/{repo}/tags")
    public ImageInfo getImageTags(@PathParam("repo") String repo) throws Exception {
        return attestationService.getAllImages().stream()
                .filter(i -> i.repository().equals(repo) || i.repository().equals("oci/" + repo))
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Repository not found: " + repo));
    }

    /**
     * Lists OCI referrers (attestations and signatures) attached to an image digest.
     * Returns the entries from the {@code sha256-{digest}} attestation index tag.
     */
    @GET
    @Path("/referrers/{repo}/{digest}")
    public List<ReferrerInfo> getReferrers(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest) throws Exception {
        return attestationService.getReferrers("oci/" + repo, "sha256:" + digest);
    }

    /**
     * Returns decoded attestation payloads for an image, with signer metadata extracted
     * from the Fulcio certificates in each sigstore bundle. Excludes cosign signatures.
     */
    @GET
    @Path("/attestations/{repo}/{digest}")
    public List<AttestationDetail> getAttestations(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest) {
        return attestationService.getAllAttestations("oci/" + repo, "sha256:" + digest);
    }

    /** Returns only SLSA provenance attestations for an image. */
    @GET
    @Path("/attestations/{repo}/{digest}/slsa")
    public List<AttestationDetail> getSlsaProvenance(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest) {
        return attestationService.getSlsaProvenance("oci/" + repo, "sha256:" + digest);
    }

    /** Returns only dependency signature attestations for an image. */
    @GET
    @Path("/attestations/{repo}/{digest}/dependency-signatures")
    public List<AttestationDetail> getDependencySignatures(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest) {
        return attestationService.getDependencySignatures("oci/" + repo, "sha256:" + digest);
    }

    /** Returns the raw OCI manifest JSON for a specific referrer. */
    @GET
    @Path("/referrers/{repo}/{digest}/manifest/{referrerDigest}")
    public Response getReferrerManifest(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest,
            @PathParam("referrerDigest") String referrerDigest) throws Exception {
        var manifest = attestationService.getReferrerManifest("oci/" + repo, "sha256:" + referrerDigest);
        if (manifest == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        return Response.ok(manifest).build();
    }

    /** Returns the decoded in-toto statement payload for a specific referrer's sigstore bundle. */
    @GET
    @Path("/referrers/{repo}/{digest}/payload/{referrerDigest}")
    public Response getReferrerPayload(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest,
            @PathParam("referrerDigest") String referrerDigest) throws Exception {
        var payload = attestationService.getReferrerPayload("oci/" + repo, "sha256:" + referrerDigest);
        if (payload == null) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }
        return Response.ok(payload).build();
    }

    /**
     * Triggers cryptographic verification of attestations via cosign CLI.
     *
     * <p>Runs {@code cosign verify-attestation} to validate signatures against the
     * Fulcio root CA and check the Rekor transparency log. This is an on-demand operation
     * — attestation payloads can be browsed without verification.
     *
     * @param predicateType cosign predicate type filter — use {@code "slsaprovenance"} for
     *                      SLSA or the full URI for custom types
     */
    @POST
    @Path("/verify/{repo}/{digest}")
    public VerificationResult verifyAttestation(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest,
            @QueryParam("type") String predicateType) {
        if (predicateType == null || predicateType.isBlank()) {
            predicateType = "slsaprovenance";
        }
        return attestationService.verifyAttestation("oci/" + repo, "sha256:" + digest, predicateType);
    }

    /** Verifies the cosign image signature using {@code cosign verify}. */
    @POST
    @Path("/verify-signature/{repo}/{digest}")
    public VerificationResult verifySignature(
            @PathParam("repo") String repo,
            @PathParam("digest") String digest) {
        return attestationService.verifySignature("oci/" + repo, "sha256:" + digest);
    }

    @ConfigProperty(name = "attestation-viewer.rekor.ui-url", defaultValue = "")
    String rekorUiUrl;

    @ConfigProperty(name = "attestation-viewer.cosign.tuf-mirror", defaultValue = "")
    String tufMirror;

    @ConfigProperty(name = "attestation-viewer.registry.host")
    String registryHost;

    @ConfigProperty(name = "attestation-viewer.tpa.ui-url", defaultValue = "")
    String tpaUiUrl;

    /** Returns frontend configuration including the Rekor search UI URL and TPA URL. */
    @GET
    @Path("/config")
    public Map<String, String> getConfig() {
        return Map.of("status", "ok", "rekorUiUrl", rekorUiUrl, "tpaUiUrl", tpaUiUrl);
    }

    /** Resolves a TPA deep link for an SBOM by its CycloneDX serialNumber. */
    @GET
    @Path("/tpa-link")
    public Response getTpaLink(@QueryParam("serialNumber") String serialNumber) {
        if (serialNumber == null || serialNumber.isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", "serialNumber required")).build();
        }
        String link = tpaClient.resolveSbomLink(serialNumber);
        if (link == null) {
            return Response.status(Response.Status.NOT_FOUND).entity(Map.of("error", "SBOM not found in TPA")).build();
        }
        return Response.ok(Map.of("url", link)).build();
    }

    /** Returns system info: cosign version, registry, and TAS endpoints. */
    @GET
    @Path("/info")
    public Map<String, String> getInfo() {
        String appsDomain = registryHost.replaceFirst("^nexus-oci-[^.]+\\.", "");
        return Map.of(
                "cosignVersion", cosignRunner.getVersion(),
                "registry", registryHost,
                "tufMirror", tufMirror,
                "rekorUrl", "https://rekor-server-trusted-artifact-signer." + appsDomain,
                "fulcioUrl", "https://fulcio-server-trusted-artifact-signer." + appsDomain,
                "rekorUiUrl", rekorUiUrl
        );
    }
}
