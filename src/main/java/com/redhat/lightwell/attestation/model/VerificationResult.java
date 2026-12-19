package com.redhat.lightwell.attestation.model;

/**
 * Represents the signature verification state of an attestation.
 *
 * <p>An attestation goes through two states:
 * <ul>
 *   <li><b>Unverified</b> ({@code verified=false}, no {@code error}): identity metadata
 *       was extracted from the sigstore bundle's Fulcio certificate but the signature has
 *       not been cryptographically verified. Created by {@link #unverified}.</li>
 *   <li><b>Verified</b> ({@code verified=true}): cosign has confirmed the signature,
 *       validated the certificate chain against the Fulcio root (via TUF), and checked
 *       the Rekor transparency log entry. Created by {@link #success} or {@link #verified}.</li>
 * </ul>
 *
 * <p>A failed verification has {@code verified=false} with a non-null {@code error} message.
 *
 * @param verified             whether cosign has cryptographically verified this attestation
 * @param certificateIdentity  the signing identity from the Fulcio certificate SAN
 *                             (e.g. a Kubernetes SA URI or user email)
 * @param certificateOidcIssuer the OIDC issuer that authenticated the signer
 *                             (from Fulcio extension OID 1.3.6.1.4.1.57264.1.1)
 * @param rekorLogIndex        the Rekor transparency log entry index
 * @param error                error message if verification failed, null otherwise
 */
public record VerificationResult(
        boolean verified,
        String certificateIdentity,
        String certificateOidcIssuer,
        String rekorLogIndex,
        String error) {

    public static VerificationResult success(String identity, String oidcIssuer) {
        return new VerificationResult(true, identity, oidcIssuer, null, null);
    }

    public static VerificationResult verified(String identity, String oidcIssuer, String logIndex) {
        return new VerificationResult(true, identity, oidcIssuer, logIndex, null);
    }

    public static VerificationResult failure(String error) {
        return new VerificationResult(false, null, null, null, error);
    }

    public static VerificationResult pending() {
        return new VerificationResult(false, null, null, null, null);
    }

    public static VerificationResult unverified(String identity, String oidcIssuer, String logIndex) {
        return new VerificationResult(false, identity, oidcIssuer, logIndex, null);
    }
}
