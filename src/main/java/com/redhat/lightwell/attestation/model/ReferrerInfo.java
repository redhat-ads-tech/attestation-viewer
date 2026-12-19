package com.redhat.lightwell.attestation.model;

import java.util.Map;

/**
 * An entry from the OCI attestation index (the {@code sha256-<digest>} tag manifest).
 *
 * <p>Each entry represents a sigstore bundle attached to the image — either an attestation
 * (SLSA provenance, dependency signatures) or a cosign signature.
 *
 * @param digest       manifest digest of this referrer
 * @param mediaType    OCI media type (typically {@code application/vnd.oci.image.manifest.v1+json})
 * @param artifactType artifact type (e.g. {@code application/vnd.dev.sigstore.bundle.v0.3+json})
 * @param size         manifest size in bytes
 * @param annotations  OCI annotations including {@code dev.sigstore.bundle.predicateType}
 *                     and {@code org.opencontainers.image.created}
 */
public record ReferrerInfo(
        String digest,
        String mediaType,
        String artifactType,
        long size,
        Map<String, String> annotations) {
}
