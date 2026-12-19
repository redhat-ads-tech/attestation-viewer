package com.redhat.lightwell.attestation.model;

/**
 * Summary metadata for a decoded attestation, extracted from the sigstore bundle.
 *
 * @param index         position in the attestation list for this image
 * @param predicateType in-toto predicate type URI (e.g. {@code "https://slsa.dev/provenance/v0.2"})
 * @param date          attestation timestamp (from predicate metadata or OCI annotation)
 * @param signer        signing identity from the Fulcio certificate SAN (e.g. a K8s SA URI)
 * @param buildType     for SLSA provenance: {@code "tekton.dev/v1/TaskRun"} or {@code "tekton.dev/v1/PipelineRun"}
 * @param verification  signature verification state — initially unverified (bundle-extracted),
 *                      updated to verified after cosign check
 */
public record AttestationSummary(
        int index,
        String predicateType,
        String date,
        String signer,
        String buildType,
        VerificationResult verification) {
}
