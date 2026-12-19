package com.redhat.lightwell.attestation.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.redhat.lightwell.attestation.model.VerificationResult;
import org.jboss.logging.Logger;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;

/**
 * Extracts signer identity and transparency log metadata from sigstore bundles
 * without performing cryptographic verification.
 *
 * <h3>Sigstore bundle structure</h3>
 *
 * <p>Each attestation in the OCI registry is stored as a sigstore bundle
 * ({@code application/vnd.dev.sigstore.bundle.v0.3+json}) containing:
 * <pre>
 * {
 *   "verificationMaterial": {
 *     "certificate": {
 *       "rawBytes": "&lt;base64 DER-encoded Fulcio certificate&gt;"
 *     },
 *     "tlogEntries": [{
 *       "logIndex": "120",
 *       "logId": { "keyId": "..." },
 *       ...
 *     }]
 *   },
 *   "dsseEnvelope": { ... }
 * }
 * </pre>
 *
 * <h3>Fulcio certificates and signing identity</h3>
 *
 * <p>Fulcio is the certificate authority in the Sigstore ecosystem. It issues short-lived
 * X.509 certificates (~10 min validity) based on OIDC identity tokens. The certificate
 * embeds the signer's identity in the Subject Alternative Name (SAN):
 * <ul>
 *   <li><b>Kubernetes service accounts</b> (Tekton Chains): SAN type URI, e.g.
 *       {@code https://kubernetes.io/namespaces/openshift-pipelines/serviceaccounts/tekton-chains-controller}</li>
 *   <li><b>Human users</b> (Keycloak SSO): SAN type email, e.g. {@code user1@demo.redhat.com}</li>
 * </ul>
 *
 * <p>The OIDC issuer that authenticated the signer is stored in a Fulcio-specific X.509
 * extension with OID {@code 1.3.6.1.4.1.57264.1.1}:
 * <ul>
 *   <li>{@code https://kubernetes.default.svc} — Kubernetes SA token (Tekton Chains, pipeline tasks)</li>
 *   <li>{@code https://sso.example.com/realms/sso} — Keycloak user authentication</li>
 * </ul>
 *
 * <p><b>Important:</b> This class reads identity data from the bundle but does NOT verify
 * the certificate chain or signature. Use {@link CosignRunner#verifyAttestation} for
 * cryptographic verification via cosign.
 */
public class CertificateParser {

    private static final Logger LOG = Logger.getLogger(CertificateParser.class);

    /** Fulcio extension OID for the OIDC issuer URL that authenticated the signer. */
    private static final String OIDC_ISSUER_OID = "1.3.6.1.4.1.57264.1.1";

    /**
     * Extracts signer identity, OIDC issuer, and Rekor log index from a sigstore bundle.
     *
     * <p>Returns an {@linkplain VerificationResult#unverified unverified} result — the
     * identity data is extracted but not cryptographically proven. The caller should use
     * cosign for actual verification when the user requests it.
     *
     * @param bundle parsed JSON of a sigstore bundle blob
     * @return unverified result with identity metadata, or null if the bundle lacks a certificate
     */
    public static VerificationResult extractSignerFromBundle(JsonNode bundle) {
        try {
            var vm = bundle.get("verificationMaterial");
            if (vm == null || !vm.has("certificate")) return null;

            var certNode = vm.get("certificate");
            if (!certNode.has("rawBytes")) return null;

            byte[] certBytes = Base64.getDecoder().decode(certNode.get("rawBytes").asText());
            var factory = CertificateFactory.getInstance("X.509");
            var cert = (X509Certificate) factory.generateCertificate(new ByteArrayInputStream(certBytes));

            String identity = extractIdentity(cert);
            String oidcIssuer = extractOidcIssuer(cert);
            String logIndex = extractTlogIndex(bundle);

            return VerificationResult.unverified(identity, oidcIssuer, logIndex);
        } catch (Exception e) {
            LOG.debugf("[cert] Failed to parse certificate from bundle: %s", e.getMessage());
            return null;
        }
    }

    /**
     * Extracts the signer identity from the certificate's Subject Alternative Name.
     * Prefers email (type 1) or URI (type 6) SANs; falls back to the subject DN.
     */
    private static String extractIdentity(X509Certificate cert) {
        try {
            var sans = cert.getSubjectAlternativeNames();
            if (sans != null) {
                for (var san : sans) {
                    int type = (Integer) san.get(0);
                    String value = san.get(1).toString();
                    if (type == 1 || type == 6) {
                        return value;
                    }
                }
            }
        } catch (Exception e) {
            LOG.debugf("[cert] Failed to extract SAN: %s", e.getMessage());
        }

        return cert.getSubjectX500Principal().getName();
    }

    /**
     * Extracts the Rekor transparency log entry index from the bundle's
     * {@code verificationMaterial.tlogEntries[0].logIndex} field.
     *
     * <p>The log index uniquely identifies the signing event in Rekor and can be
     * used to look up the full entry in the Rekor search UI.
     */
    private static String extractTlogIndex(JsonNode bundle) {
        try {
            var vm = bundle.get("verificationMaterial");
            if (vm == null || !vm.has("tlogEntries")) return null;
            var entries = vm.get("tlogEntries");
            if (entries.isArray() && !entries.isEmpty()) {
                var first = entries.get(0);
                if (first.has("logIndex")) {
                    return first.get("logIndex").asText();
                }
            }
        } catch (Exception e) {
            LOG.debugf("[cert] Failed to extract tlog index: %s", e.getMessage());
        }
        return null;
    }

    /**
     * Extracts the OIDC issuer URL from the Fulcio-specific X.509 extension
     * (OID {@code 1.3.6.1.4.1.57264.1.1}).
     *
     * <p>The extension value is ASN.1-encoded; we scan the raw bytes for an HTTP(S) URL
     * prefix since the value contains ASN.1 wrapper bytes before the UTF-8 string.
     */
    private static String extractOidcIssuer(X509Certificate cert) {
        try {
            byte[] extValue = cert.getExtensionValue(OIDC_ISSUER_OID);
            if (extValue == null) return null;

            String raw = new String(extValue);
            int httpsIdx = raw.indexOf("https://");
            if (httpsIdx >= 0) return raw.substring(httpsIdx);
            int httpIdx = raw.indexOf("http://");
            if (httpIdx >= 0) return raw.substring(httpIdx);

            return null;
        } catch (Exception e) {
            LOG.debugf("[cert] Failed to extract OIDC issuer: %s", e.getMessage());
            return null;
        }
    }
}
