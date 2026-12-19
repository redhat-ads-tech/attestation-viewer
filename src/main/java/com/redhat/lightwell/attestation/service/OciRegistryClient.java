package com.redhat.lightwell.attestation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.redhat.lightwell.attestation.model.ImageInfo;
import com.redhat.lightwell.attestation.model.ReferrerInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Client for interacting with an OCI-compliant container registry using the
 * <a href="https://docs.docker.com/registry/spec/api/">Docker Registry HTTP API V2</a>.
 *
 * <p>This client provides read-only access to:
 * <ul>
 *   <li>Repository catalog ({@code GET /v2/_catalog})</li>
 *   <li>Tag listing ({@code GET /v2/{name}/tags/list})</li>
 *   <li>Manifest retrieval ({@code GET /v2/{name}/manifests/{reference}})</li>
 *   <li>Blob download ({@code GET /v2/{name}/blobs/{digest}})</li>
 * </ul>
 *
 * <h3>Attestation discovery via {@code sha256-*} tags</h3>
 *
 * <p>When Tekton Chains stores attestations using the sigstore-bundle format
 * ({@code storage.oci.encoding-format: sigstore-bundle}), it creates an OCI image index
 * at a tag derived from the subject image's digest:
 * <pre>
 *   sha256-{digest_hex}
 * </pre>
 * This index manifest lists all attestation artifacts (SLSA provenance, cosign signatures,
 * custom attestations) as entries with {@code artifactType} and annotation metadata including
 * the {@code dev.sigstore.bundle.predicateType}.
 *
 * <p>{@link #getReferrers(String, String)} fetches this tag to enumerate all attestations
 * attached to an image.
 */
@ApplicationScoped
public class OciRegistryClient {

    private static final Logger LOG = Logger.getLogger(OciRegistryClient.class);

    @ConfigProperty(name = "attestation-viewer.registry.host")
    String registryHost;

    @ConfigProperty(name = "attestation-viewer.registry.scheme", defaultValue = "https")
    String registryScheme;

    @Inject
    ObjectMapper mapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /**
     * Lists all repositories in the registry via {@code GET /v2/_catalog}.
     *
     * @return list of repository names (e.g. {@code ["oci/wire-transfer-audit", "oci/benefits-mgmt-app"]})
     */
    public List<String> listRepositories() throws Exception {
        var url = registryScheme + "://" + registryHost + "/v2/_catalog";
        LOG.infof("[registry] Listing repositories: %s", url);

        var request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            LOG.warnf("[registry] Catalog returned %d: %s", response.statusCode(), response.body());
            return List.of();
        }

        var root = mapper.readTree(response.body());
        var repos = new ArrayList<String>();
        if (root.has("repositories")) {
            for (var node : root.get("repositories")) {
                repos.add(node.asText());
            }
        }
        LOG.infof("[registry] Found %d repositories", repos.size());
        return repos;
    }

    /**
     * Lists image tags for a repository, filtering out cosign-generated internal tags.
     *
     * <p>Cosign and Tekton Chains create several synthetic tags alongside each image:
     * <ul>
     *   <li>{@code sha256-{hex}} — sigstore-bundle attestation index (new format)</li>
     *   <li>{@code sha256-{hex}.att} — legacy DSSE attestation layers</li>
     *   <li>{@code sha256-{hex}.sig} — legacy detached signatures</li>
     * </ul>
     * These are excluded from the returned list since they are not user-facing image tags.
     *
     * <p>For each remaining tag, the manifest is fetched to obtain the image digest,
     * media type, and size via the {@code Docker-Content-Digest} response header.
     *
     * @param repository the repository name (e.g. {@code "oci/wire-transfer-audit"})
     * @return image info with filtered tags and their manifest metadata
     */
    public ImageInfo getImageTags(String repository) throws Exception {
        var url = registryScheme + "://" + registryHost + "/v2/" + repository + "/tags/list";
        LOG.infof("[registry] Listing tags for %s", repository);

        var request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/json")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            LOG.warnf("[registry] Tags for %s returned %d", repository, response.statusCode());
            return new ImageInfo(repository, registryHost, List.of());
        }

        var root = mapper.readTree(response.body());
        var tags = new ArrayList<ImageInfo.TagInfo>();

        if (root.has("tags") && !root.get("tags").isNull()) {
            for (var tagNode : root.get("tags")) {
                String tagName = tagNode.asText();
                // Skip cosign-generated tags (attestations, signatures)
                if (tagName.startsWith("sha256-") || tagName.contains(".att") || tagName.contains(".sig")) {
                    continue;
                }
                try {
                    var manifest = getManifest(repository, tagName);
                    if (manifest != null) {
                        String created = "";
                        var manifestContent = getManifestContent(repository, tagName);
                        if (manifestContent != null && manifestContent.has("annotations")) {
                            var ann = manifestContent.get("annotations");
                            if (ann.has("org.opencontainers.image.created")) {
                                created = ann.get("org.opencontainers.image.created").asText();
                            }
                        }
                        tags.add(new ImageInfo.TagInfo(tagName, manifest.digest(),
                                manifest.mediaType(), manifest.size(), created));
                    }
                } catch (Exception e) {
                    LOG.warnf("[registry] Failed to get manifest for %s:%s: %s", repository, tagName, e.getMessage());
                    tags.add(new ImageInfo.TagInfo(tagName, "", "", 0, ""));
                }
            }
        }

        return new ImageInfo(repository, registryHost, tags);
    }

    /** Digest, media type, and size extracted from a manifest HEAD/GET response. */
    public record ManifestInfo(String digest, String mediaType, long size) {}

    /**
     * Retrieves manifest metadata for a given tag or digest reference.
     *
     * <p>Sends {@code GET /v2/{name}/manifests/{reference}} with Accept headers for
     * OCI and Docker manifest formats. The image digest is returned via the
     * {@code Docker-Content-Digest} response header.
     *
     * @param repository the repository name
     * @param reference  a tag name or digest (e.g. {@code "latest"} or {@code "sha256:abc..."})
     * @return manifest metadata, or null if not found
     */
    public ManifestInfo getManifest(String repository, String reference) throws Exception {
        var url = registryScheme + "://" + registryHost + "/v2/" + repository + "/manifests/" + reference;

        var request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/vnd.oci.image.manifest.v1+json, "
                        + "application/vnd.docker.distribution.manifest.v2+json, "
                        + "application/vnd.oci.image.index.v1+json, "
                        + "application/vnd.docker.distribution.manifest.list.v2+json")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            return null;
        }

        String digest = response.headers().firstValue("docker-content-digest").orElse("");
        String contentType = response.headers().firstValue("content-type").orElse("");
        long contentLength = response.headers().firstValueAsLong("content-length").orElse(0);

        return new ManifestInfo(digest, contentType, contentLength);
    }

    /**
     * Discovers attestations and signatures attached to an image by fetching the
     * sigstore-bundle attestation index stored at the {@code sha256-{digest_hex}} tag.
     *
     * <p>The index
     * manifest is an OCI image index whose entries describe each attached artifact:
     * <pre>
     * {
     *   "manifests": [
     *     {
     *       "digest": "sha256:...",
     *       "artifactType": "application/vnd.dev.sigstore.bundle.v0.3+json",
     *       "annotations": {
     *         "dev.sigstore.bundle.predicateType": "https://slsa.dev/provenance/v0.2",
     *         "dev.sigstore.bundle.content": "dsse-envelope",
     *         "org.opencontainers.image.created": "2026-12-18T22:14:04Z"
     *       }
     *     },
     *     ...
     *   ]
     * }
     * </pre>
     *
     * <p>The {@code dev.sigstore.bundle.predicateType} annotation identifies what kind of
     * attestation each entry contains (SLSA provenance, dependency signatures, cosign signature).
     *
     * @param repository the repository name (e.g. {@code "oci/wire-transfer-audit"})
     * @param digest     the image digest (e.g. {@code "sha256:524663b8..."})
     * @return list of referrer entries with their annotations, or empty if no attestation tag exists
     */
    public List<ReferrerInfo> getReferrers(String repository, String digest) throws Exception {
        String digestHash = digest.replace("sha256:", "");
        String tag = "sha256-" + digestHash;

        LOG.infof("[registry] Fetching attestation index for %s:%s", repository, tag);

        var manifestNode = getManifestContent(repository, tag);
        if (manifestNode == null) {
            LOG.infof("[registry] No attestation tag found for %s@%s", repository, digest);
            return List.of();
        }

        var referrers = new ArrayList<ReferrerInfo>();

        if (manifestNode.has("manifests")) {
            for (var manifest : manifestNode.get("manifests")) {
                var annotations = new java.util.HashMap<String, String>();
                if (manifest.has("annotations")) {
                    var annNode = manifest.get("annotations");
                    var fields = annNode.fields();
                    while (fields.hasNext()) {
                        var entry = fields.next();
                        annotations.put(entry.getKey(), entry.getValue().asText());
                    }
                }

                referrers.add(new ReferrerInfo(
                        manifest.has("digest") ? manifest.get("digest").asText() : "",
                        manifest.has("mediaType") ? manifest.get("mediaType").asText() : "",
                        manifest.has("artifactType") ? manifest.get("artifactType").asText() : "",
                        manifest.has("size") ? manifest.get("size").asLong() : 0,
                        annotations));
            }
        }

        LOG.infof("[registry] Found %d referrers for %s@%s", referrers.size(), repository, digest);
        return referrers;
    }

    /**
     * Fetches the full manifest JSON for a given reference (tag or digest).
     *
     * <p>Unlike {@link #getManifest}, which returns only metadata from response headers,
     * this method parses and returns the complete manifest body. Used to inspect attestation
     * index manifests and individual sigstore bundle manifests.
     *
     * @param repository the repository name
     * @param digest     a tag or digest reference
     * @return parsed manifest JSON, or null if not found
     */
    public JsonNode getManifestContent(String repository, String digest) throws Exception {
        var url = registryScheme + "://" + registryHost + "/v2/" + repository + "/manifests/" + digest;

        var request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Accept", "application/vnd.oci.image.manifest.v1+json, "
                        + "application/vnd.docker.distribution.manifest.v2+json")
                .timeout(Duration.ofSeconds(15))
                .GET()
                .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            return null;
        }
        return mapper.readTree(response.body());
    }

    /**
     * Downloads a blob (layer content) by its digest via {@code GET /v2/{name}/blobs/{digest}}.
     *
     * <p>For sigstore bundles, the blob contains a JSON document with the structure:
     * <pre>
     * {
     *   "mediaType": "application/vnd.dev.sigstore.bundle.v0.3+json",
     *   "verificationMaterial": {
     *     "certificate": { "rawBytes": "&lt;base64 Fulcio cert&gt;" },
     *     "tlogEntries": [{ "logIndex": "120", ... }]
     *   },
     *   "dsseEnvelope": {
     *     "payloadType": "application/vnd.in-toto+json",
     *     "payload": "&lt;base64 in-toto statement&gt;",
     *     "signatures": [...]
     *   }
     * }
     * </pre>
     *
     * @param repository the repository name
     * @param digest     the blob digest (e.g. {@code "sha256:abf7a5fe..."})
     * @return raw blob bytes
     */
    public byte[] getBlob(String repository, String digest) throws Exception {
        var url = registryScheme + "://" + registryHost + "/v2/" + repository + "/blobs/" + digest;

        var request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(30))
                .GET()
                .build();

        var response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            throw new RuntimeException("Blob fetch failed with status " + response.statusCode());
        }
        return response.body();
    }
}
