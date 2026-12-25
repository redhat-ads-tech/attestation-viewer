package com.redhat.lightwell.attestation.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.redhat.lightwell.attestation.model.VerificationResult;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Wraps the cosign CLI binary to perform cryptographic verification of attestations.
 *
 * <p>This class does NOT use cosign to extract attestation payloads — that is handled
 * by {@link OciRegistryClient} via direct registry API calls. The cosign CLI is used
 * exclusively for its verification capabilities:
 * <ol>
 *   <li>Validating the DSSE envelope signature against the embedded Fulcio certificate</li>
 *   <li>Checking the certificate chain back to the Fulcio root CA (via TUF trust root)</li>
 *   <li>Confirming the signing event exists in the Rekor transparency log</li>
 * </ol>
 *
 * <h3>TUF initialization</h3>
 *
 * <p>Before cosign can verify signatures, it needs the trust root for the cluster's
 * Trusted Artifact Signer (TAS) deployment. This is downloaded once via
 * {@code cosign initialize --mirror=<TUF mirror URL>} and cached at
 * {@code $HOME/.sigstore/root/}. The TUF root contains:
 * <ul>
 *   <li>Fulcio root certificate — for validating signing certificates</li>
 *   <li>Rekor public key — for verifying transparency log entries</li>
 *   <li>CTFE key — Certificate Transparency Frontend key</li>
 * </ul>
 *
 * <h3>Why shell out to cosign instead of using libraries?</h3>
 *
 * <p>Cosign's verification logic involves Fulcio certificate chain validation, Rekor log
 * verification, and TUF root management — complex cryptographic operations that the
 * cosign CLI already implements correctly. Shelling out avoids reimplementing this in Java
 * and stays in sync with the cluster's cosign version (fetched from the TAS CLI server).
 *
 * <h3>Verification command</h3>
 *
 * <pre>
 * cosign verify-attestation \
 *   --type=&lt;predicateType&gt; \
 *   --certificate-identity-regexp='.*' \
 *   --certificate-oidc-issuer-regexp='.*' \
 *   &lt;registry&gt;/&lt;repo&gt;{@literal @}sha256:&lt;digest&gt;
 * </pre>
 *
 * <p>Broad identity/issuer regexps are used because attestations may be signed by different
 * identities (Tekton Chains SA, pipeline SA, human users). The actual identity is extracted
 * from the bundle certificate by {@link CertificateParser}.
 */
@ApplicationScoped
public class CosignRunner {

    private static final Logger LOG = Logger.getLogger(CosignRunner.class);
    private static final Pattern CERT_IDENTITY_PATTERN =
            Pattern.compile("Certificate subject:\\s*(.+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern OIDC_ISSUER_PATTERN =
            Pattern.compile("Certificate issuer URL:\\s*(.+)", Pattern.CASE_INSENSITIVE);

    @ConfigProperty(name = "attestation-viewer.cosign.bin", defaultValue = "cosign")
    String cosignBin;

    @ConfigProperty(name = "attestation-viewer.cosign.tuf-mirror", defaultValue = "")
    Optional<String> tufMirror;

    @Inject
    ObjectMapper mapper;

    private volatile boolean initialized = false;

    /**
     * Initializes the TUF trust root from the cluster's TAS mirror.
     * Called automatically before the first verification. Idempotent — skips if already done.
     */
    public void initialize() {
        if (initialized || tufMirror.isEmpty() || tufMirror.get().isBlank()) {
            return;
        }

        try {
            String mirror = tufMirror.get();
            LOG.infof("[cosign] Initializing TUF root: mirror=%s", mirror);

            var result = runCosign(List.of(
                    "initialize",
                    "--mirror=" + mirror,
                    "--root=" + mirror + "/root.json"),
                    60);

            if (result.exitCode() == 0) {
                initialized = true;
                LOG.info("[cosign] TUF initialization successful");
            } else {
                LOG.errorf("[cosign] TUF initialization failed: %s", result.stderr());
            }
        } catch (Exception e) {
            LOG.errorf(e, "[cosign] TUF initialization error");
        }
    }

    /**
     * Cryptographically verifies all attestations of a given predicate type on an image.
     *
     * <p>Runs {@code cosign verify-attestation} which:
     * <ol>
     *   <li>Discovers attestation bundles via the OCI referrers API or fallback tag</li>
     *   <li>Filters by the specified {@code --type} (predicate type)</li>
     *   <li>For each matching attestation:
     *     <ul>
     *       <li>Validates the DSSE envelope signature</li>
     *       <li>Verifies the Fulcio certificate chain against the TUF root</li>
     *       <li>Checks the Rekor transparency log entry</li>
     *     </ul>
     *   </li>
     * </ol>
     *
     * <p>On success, returns a {@link VerificationResult} with {@code verified=true}.
     * On failure (bad signature, missing attestation, etc.), returns a result with the error message.
     *
     * @param imageRef      full image reference including digest (e.g.
     *                      {@code nexus-oci-9xhds.example.com/oci/wire-transfer-audit@sha256:524663b8...})
     * @param predicateType the in-toto predicate type to verify (e.g. {@code "slsaprovenance"} or
     *                      {@code "https://lightwell.redhat.com/dependency-signatures/v1"})
     * @return verification result indicating success or failure
     */
    public VerificationResult verifyAttestation(String imageRef, String predicateType) {
        initialize();
        try {
            var args = new ArrayList<>(List.of(
                    "verify-attestation",
                    "--type=" + predicateType,
                    "--certificate-identity-regexp=.*",
                    "--certificate-oidc-issuer-regexp=.*"));
            args.add(imageRef);

            LOG.infof("[cosign] Verifying: type=%s image=%s", predicateType, imageRef);
            var result = runCosign(args, 30);

            if (result.exitCode() != 0) {
                String stderr = result.stderr();
                if (stderr.contains("no matching attestations") ||
                    stderr.contains("none of the attestations matched")) {
                    return VerificationResult.failure("no matching attestations");
                }
                LOG.warnf("[cosign] verify-attestation failed: %s", stderr);
                return VerificationResult.failure(stderr.lines().findFirst().orElse("verification failed"));
            }

            return parseVerificationOutput(result.stderr());

        } catch (Exception e) {
            LOG.errorf(e, "[cosign] Error verifying attestation for %s", imageRef);
            return VerificationResult.failure(e.getMessage());
        }
    }

    /**
     * Cryptographically verifies the cosign image signature (not an attestation).
     * Uses {@code cosign verify} instead of {@code cosign verify-attestation}.
     */
    public VerificationResult verifySignature(String imageRef) {
        initialize();
        try {
            var args = new ArrayList<>(List.of(
                    "verify",
                    "--certificate-identity-regexp=.*",
                    "--certificate-oidc-issuer-regexp=.*"));
            args.add(imageRef);

            LOG.infof("[cosign] Verifying signature: image=%s", imageRef);
            var result = runCosign(args, 30);

            if (result.exitCode() != 0) {
                LOG.warnf("[cosign] verify failed: %s", result.stderr());
                return VerificationResult.failure(result.stderr().lines().findFirst().orElse("verification failed"));
            }

            return parseVerificationOutput(result.stderr());

        } catch (Exception e) {
            LOG.errorf(e, "[cosign] Error verifying signature for %s", imageRef);
            return VerificationResult.failure(e.getMessage());
        }
    }

    /**
     * Parses cosign's stderr output for certificate identity and OIDC issuer information.
     * Cosign prints these when the {@code -d} flag is used; without it, we get a basic
     * success confirmation and return a verified result without identity details.
     */
    private VerificationResult parseVerificationOutput(String stderr) {
        String identity = null;
        String oidcIssuer = null;

        for (String line : stderr.split("\n")) {
            line = line.trim();

            var identityMatcher = CERT_IDENTITY_PATTERN.matcher(line);
            if (identityMatcher.find()) {
                identity = identityMatcher.group(1).trim();
            }

            var issuerMatcher = OIDC_ISSUER_PATTERN.matcher(line);
            if (issuerMatcher.find()) {
                oidcIssuer = issuerMatcher.group(1).trim();
            }
        }

        return VerificationResult.success(identity, oidcIssuer);
    }

    public String getVersion() {
        try {
            var result = runCosign(List.of("version"), 10);
            if (result.exitCode() == 0) {
                for (String line : result.stdout().split("\n")) {
                    line = line.trim();
                    if (line.startsWith("GitVersion:")) {
                        return line.substring("GitVersion:".length()).trim();
                    }
                }
            }
            return "unknown";
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    /** Exit code, stdout, and stderr from a cosign subprocess invocation. */
    public record CosignResult(int exitCode, String stdout, String stderr) {}

    /**
     * Runs the cosign binary as a subprocess with the given arguments.
     * Uses virtual threads for non-blocking stdout/stderr consumption.
     */
    private CosignResult runCosign(List<String> args, int timeoutSeconds) throws Exception {
        var command = new ArrayList<String>();
        command.add(cosignBin);
        command.addAll(args);

        LOG.debugf("[cosign] Running: %s", String.join(" ", command));

        var pb = new ProcessBuilder(command);
        pb.environment().put("COSIGN_EXPERIMENTAL", "1");
        var process = pb.start();

        var stdoutStream = new ByteArrayOutputStream();
        var stderrStream = new ByteArrayOutputStream();

        Thread stdoutReader = Thread.ofVirtual().start(() -> {
            try { process.getInputStream().transferTo(stdoutStream); } catch (Exception ignored) {}
        });
        Thread stderrReader = Thread.ofVirtual().start(() -> {
            try { process.getErrorStream().transferTo(stderrStream); } catch (Exception ignored) {}
        });

        boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        stdoutReader.join(2000);
        stderrReader.join(2000);

        if (!finished) {
            process.destroyForcibly();
            return new CosignResult(-1, "", "timeout after " + timeoutSeconds + "s");
        }

        return new CosignResult(
                process.exitValue(),
                stdoutStream.toString(StandardCharsets.UTF_8),
                stderrStream.toString(StandardCharsets.UTF_8));
    }
}
