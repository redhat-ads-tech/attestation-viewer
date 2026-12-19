package com.redhat.lightwell.attestation.model;

import java.util.List;

/**
 * A container image repository and its tags, as discovered from the OCI registry.
 *
 * @param repository repository path (e.g. {@code "oci/wire-transfer-audit"})
 * @param registry   registry hostname (e.g. {@code "nexus-oci-9xhds.apps.ocp.example.com"})
 * @param tags       user-facing tags (cosign-internal {@code sha256-*} tags are excluded)
 */
public record ImageInfo(
        String repository,
        String registry,
        List<TagInfo> tags) {

    /**
     * A single tag on a container image, with metadata from the manifest response.
     *
     * @param name      tag name (typically a git commit SHA)
     * @param digest    image manifest digest (e.g. {@code "sha256:524663b8..."})
     * @param mediaType OCI media type of the manifest
     * @param size      manifest size in bytes
     */
    public record TagInfo(
            String name,
            String digest,
            String mediaType,
            long size,
            String created) {
    }
}
