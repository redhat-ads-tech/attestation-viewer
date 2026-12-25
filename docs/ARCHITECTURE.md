# Architecture

## Overview

The Attestation Viewer is a web application for browsing and verifying cryptographic attestations on container images stored in an OCI registry. It visualises Tekton Chains SLSA provenance, cosign signatures, and custom dependency signature verification reports.

```
┌────────────────────────────────────────────────────────────┐
│  Browser (React 18 + PatternFly 6)                         │
│  - Image browser with tag selection                        │
│  - OCI referrer listing                                    │
│  - SLSA provenance inspector with per-attestation verify   │
│  - Dependency signature report with filterable table       │
│  - Interactive JSON tree viewer                            │
└───────────────────┬────────────────────────────────────────┘
                    │ REST API (JSON)
┌───────────────────▼────────────────────────────────────────┐
│  Quarkus 3.40 Backend (JVM, UBI 9)                         │
│                                                            │
│  ┌────────────────┐  ┌───────────────┐  ┌───────────────┐  │
│  │ Attestation    │  │ OCI Registry  │  │ Certificate   │  │
│  │ Resource       │  │ Client        │  │ Parser        │  │
│  │ (REST API)     │  │ (HTTP V2 API) │  │ (Fulcio x509) │  │
│  └────────┬───────┘  └───────┬───────┘  └───────┬───────┘  │
│           │                  │                  │          │
│  ┌────────▼──────────────────▼──────────────────▼───────┐  │
│  │ Attestation Service                                   │  │
│  │ - Fetches sigstore bundles from registry              │  │
│  │ - Decodes DSSE envelopes → in-toto statements         │  │
│  │ - Extracts signer identity from Fulcio certificates   │  │
│  └────────┬──────────────────────────────────────────────┘  │
│           │                                                │
│  ┌────────▼───────┐                                        │
│  │ Cosign Runner  │  Shells out to cosign CLI binary       │
│  │ (subprocess)   │  for cryptographic verification only   │
│  └────────────────┘                                        │
└────────────────────────────────────────────────────────────┘
```

## Technology Stack

| Layer | Technology | Why |
|-------|-----------|-----|
| Backend | Quarkus 3.40 (Java 21) | Cloud-native Java, fast startup, live reload in dev |
| Frontend | React 18 + Vite + PatternFly 6 | Red Hat design system, matches OpenShift Console style |
| Signing verification | cosign CLI (subprocess) | Keyless verification via Fulcio/Rekor — no need to reimplement in Java |
| Container | Multi-stage Containerfile (UBI 9) | Node build → Maven build → JRE runtime |

## Data Flow: From Registry to UI

### 1. Image Discovery

The backend queries the OCI registry using the Docker Registry HTTP V2 API:

```
GET /v2/_catalog                        → list all repositories
GET /v2/{repo}/tags/list                → list tags for a repository
GET /v2/{repo}/manifests/{tag}          → get manifest (digest, size, mediaType)
```

Tags starting with `sha256-` are filtered out of the image list — these are cosign's attestation index tags, not user-facing image tags.

### 2. Attestation Discovery via sha256-* Tags

When Tekton Chains stores attestations using the sigstore-bundle format, it creates an OCI image index at a tag derived from the subject image's digest:

```
sha256-{digest_hex}
```

The backend fetches this index to enumerate all attached attestations:

```
GET /v2/{repo}/manifests/sha256-{digest}   → OCI image index
```

The index contains entries like:

```json
{
  "manifests": [
    {
      "digest": "sha256:...",
      "artifactType": "application/vnd.dev.sigstore.bundle.v0.3+json",
      "annotations": {
        "dev.sigstore.bundle.predicateType": "https://slsa.dev/provenance/v0.2",
        "org.opencontainers.image.created": "2026-12-18T22:14:04Z"
      }
    }
  ]
}
```

### 3. Attestation Payload Extraction

For each referrer entry, the backend fetches the sigstore bundle manifest and its layer blob:

```
GET /v2/{repo}/manifests/{referrer-digest}  → sigstore bundle manifest
GET /v2/{repo}/blobs/{layer-digest}         → sigstore bundle JSON
```

The bundle JSON contains:

```json
{
  "verificationMaterial": {
    "certificate": { "rawBytes": "<base64 DER Fulcio cert>" },
    "tlogEntries": [{ "logIndex": "120", ... }]
  },
  "dsseEnvelope": {
    "payload": "<base64 in-toto statement>",
    "signatures": [...]
  }
}
```

The backend:
1. Base64-decodes `dsseEnvelope.payload` to get the in-toto statement (predicate type, subject, predicate content)
2. Parses the Fulcio certificate from `verificationMaterial.certificate.rawBytes` to extract the signer identity (SAN) and OIDC issuer (extension OID `1.3.6.1.4.1.57264.1.1`)
3. Reads the Rekor log index from `verificationMaterial.tlogEntries[0].logIndex`

This gives us the attestation content and signer identity **without cosign** — but without cryptographic verification.

### 4. Cryptographic Verification via cosign

The "Verify with cosign" action runs the cosign CLI as a subprocess:

```bash
cosign verify-attestation \
  --type={predicateType} \
  --certificate-identity-regexp='.*' \
  --certificate-oidc-issuer-regexp='.*' \
  {registry}/{repo}@{digest}
```

cosign performs:
1. Validates the DSSE envelope signature
2. Verifies the Fulcio certificate chain against the TUF root
3. Checks the signing event exists in the Rekor transparency log

TUF initialization (downloading the trust root) happens once on the first verification:

```bash
cosign initialize \
  --mirror={tuf-mirror-url} \
  --root={tuf-mirror-url}/root.json
```

## Cosign Binary: Init Container Pattern

The cosign binary is **not baked into the container image**. Instead, it is fetched at pod startup from the cluster's Trusted Artifact Signer (TAS) CLI server via an init container:

```yaml
initContainers:
  - name: fetch-cosign
    image: registry.access.redhat.com/ubi9:latest
    command:
      - sh
      - -c
      - |
        curl -sL http://cli-server.trusted-artifact-signer.svc:8080/clients/linux/cosign-amd64.gz \
          | gunzip > /shared/cosign
        chmod +x /shared/cosign
    volumeMounts:
      - name: shared-bin
        mountPath: /shared
```

The main container mounts the same `emptyDir` volume at `/shared` and reads the cosign binary from there. This approach:

- **Keeps cosign in sync** with the cluster's TAS version — no image rebuild needed when TAS is upgraded
- **Separates concerns** — the app image contains only the Java application, not signing tools
- **Follows the same pattern** as other TAS-integrated applications in the cluster

The TAS CLI server (`cli-server.trusted-artifact-signer.svc:8080`) serves gzipped cosign binaries for multiple platforms at `/clients/{os}/cosign-{arch}.gz`.

## Directory Structure

```
attestation-viewer/
├── pom.xml                              ← Quarkus 3.40, Java 21
├── Containerfile                        ← Multi-stage: Node → Maven → UBI JRE runtime
├── .containerignore
├── .gitignore
├── src/main/
│   ├── java/com/redhat/lightwell/attestation/
│   │   ├── model/
│   │   │   ├── ImageInfo.java           ← Repository + tags from registry catalog
│   │   │   ├── ReferrerInfo.java        ← OCI referrer entry (attestation/signature)
│   │   │   ├── AttestationSummary.java  ← Decoded attestation metadata
│   │   │   ├── AttestationDetail.java   ← Summary + full in-toto statement payload
│   │   │   └── VerificationResult.java  ← Cosign verification state (unverified → verified)
│   │   ├── service/
│   │   │   ├── OciRegistryClient.java   ← Docker Registry HTTP V2 API client
│   │   │   ├── AttestationService.java  ← Orchestrates registry + cosign
│   │   │   ├── CertificateParser.java   ← Extracts identity from Fulcio certs in bundles
│   │   │   ├── CosignRunner.java        ← Shells out to cosign CLI for verification
│   │   │   └── TpaClient.java           ← Resolves SBOM deep links via TPA API
│   │   └── rest/
│   │       ├── AttestationResource.java ← REST endpoints (/api/*)
│   │       └── SpaRoutingFilter.java    ← Routes non-API paths to index.html
│   └── resources/
│       ├── application.properties       ← Quarkus + app config
│       └── META-INF/resources/          ← Built frontend (generated by vite build)
├── frontend/
│   ├── package.json                     ← React 18, PatternFly 6, Vite
│   ├── vite.config.ts                   ← Dev proxy + build output to META-INF/resources
│   ├── src/
│   │   ├── main.tsx                     ← React entry
│   │   ├── App.tsx                      ← Page layout, masthead, image list
│   │   ├── types.ts                     ← TypeScript interfaces for OCI/attestation data
│   │   └── components/
│   │       ├── ImageList.tsx            ← Master-detail image browser
│   │       ├── ImageDetail.tsx          ← Image detail with referrers + attestation tabs
│   │       ├── ReferrerList.tsx         ← OCI referrer table with expandable payloads
│   │       ├── CosignSignatureView.tsx  ← Cosign image signature with verify
│   │       ├── AttestationView.tsx      ← SLSA provenance table with per-row verify
│   │       ├── SbomView.tsx             ← CycloneDX/SPDX SBOM with TPA deep link
│   │       ├── DependencyReportView.tsx ← Dependency signature report visualization
│   │       ├── JsonTreeView.tsx         ← Interactive expand/collapse JSON viewer
│   │       └── InfoModal.tsx            ← System info modal (cosign version, TAS endpoints)
│   └── public/
├── deploy/
│   ├── deployment.yaml                  ← Namespace, SA, RBAC, Deployment, Service, Route
│   └── configmap.yaml                   ← Tenant-specific configuration values
└── docs/
    ├── ARCHITECTURE.md                  ← This file
    ├── multi-tenant-auth-plan.md        ← Future: Keycloak auth + multi-tenant support
    └── screenshots/                     ← README screenshots
```

## Configuration

All configuration is managed via a ConfigMap (`deploy/configmap.yaml`), making the app deployable per-tenant via ArgoCD with only ConfigMap value changes.

| ConfigMap Key | Description | Example |
|---|---|---|
| `ATTESTATION_VIEWER_REGISTRY_HOST` | Nexus OCI registry hostname for the tenant | `nexus-oci-2h5bb.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_REGISTRY_SCHEME` | Registry URL scheme | `https` |
| `ATTESTATION_VIEWER_COSIGN_TUF_MIRROR` | TUF mirror URL for cosign trust root | `https://tuf-trusted-artifact-signer.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_REKOR_UI_URL` | Rekor search UI URL (for log index links) | `https://rekor-search-ui-trusted-artifact-signer.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_TPA_UI_URL` | TPA UI base URL (for SBOM deep links) | `https://tpa-2h5bb.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_TPA_API_URL` | TPA API base URL (for SBOM lookup) | `https://tpa-2h5bb.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_TPA_KEYCLOAK_URL` | Keycloak realm URL for TPA token | `https://sso.apps.ocp.example.com/realms/sso` |
| `ATTESTATION_VIEWER_TPA_CLIENT_ID` | Keycloak client ID for TPA API access | `tpa-cli` |

Secret (not in ConfigMap):

| Key | Description | Source |
|---|---|---|
| `ATTESTATION_VIEWER_TPA_CLIENT_SECRET` | Keycloak client secret for TPA API | `oidc-cli` secret in `tpa-{guid}` namespace |

Runtime-only env vars (not in ConfigMap):

| Env Var | Description |
|---|---|
| `HOME` | Set to `/tmp` for cosign TUF cache writability |
| `ATTESTATION_VIEWER_COSIGN_BIN` | Path to cosign binary (from init container) |

## Attestation Types

The app displays five types of OCI referrers attached to each container image, each with a dedicated tab:

| Type | Predicate Type | Created By | Tab | Content |
|------|---------------|------------|-----|---------|
| Cosign Signature | `https://sigstore.dev/cosign/sign/v1` | Tekton Chains (automatic) | Cosign Signature | Keyless signature on the image digest |
| SLSA Provenance (TaskRun) | `https://slsa.dev/provenance/v0.2` | Tekton Chains (automatic) | SLSA Provenance | Build task params, source, builder ID |
| SLSA Provenance (PipelineRun) | `https://slsa.dev/provenance/v0.2` | Tekton Chains (automatic) | SLSA Provenance | Full pipeline — all tasks, params, results, timestamps |
| SBOM (CycloneDX) | `https://cyclonedx.org/bom` | `attest-sbom` task | SBOM | CycloneDX bill of materials with component and license inventory |
| Dependency Signatures | `https://lightwell.redhat.com/dependency-signatures/v1` | `attest-dependency-report` task | Dependency Signatures | Maven + Lightwell dependency signature verification report |

All referrers are stored in the unified sigstore-bundle format (`application/vnd.dev.sigstore.bundle.v0.3+json`) and signed keylessly via Fulcio/Rekor.

### Cosign Image Signature

The cosign signature is verified using `cosign verify` (not `verify-attestation`). Its payload is a simple signing envelope (`application/vnd.dev.cosign.simplesigning.v1+json`) containing the image reference and digest — not an in-toto statement. The signing identity comes from the Fulcio certificate embedded in the sigstore bundle.

### SLSA Provenance (Tekton Chains)

The SLSA provenance attestations are created **automatically** by [Tekton Chains](https://tekton.dev/docs/chains/) after each pipeline run completes. Chains monitors TaskRun and PipelineRun completions, generates in-toto SLSA v0.2 provenance statements, signs them keylessly via Fulcio/Rekor, and attaches them to the built image in the OCI registry. No pipeline task configuration is needed — Chains operates as a cluster-wide controller in the `openshift-pipelines` namespace.

The signing identity for Chains attestations is the `tekton-chains-controller` Kubernetes service account, authenticated via a projected SA token with the `trusted-artifact-signer` audience.

### Dependency Signatures (Custom Attestation)

The dependency signatures attestation is a custom predicate type created by two pipeline tasks defined in each application's `.tekton/` directory (Pipeline-as-Code):

- **`verify-dependency-signatures`** — resolves all Maven dependencies, downloads their PGP signatures (`.asc` files) or sigstore provenance bundles, and verifies each signature. Produces a structured JSON report.
- **`attest-dependency-report`** — takes the JSON report and attests it onto the container image using `cosign attest` with the predicate type `https://lightwell.redhat.com/dependency-signatures/v1`.

These tasks are part of the `build-push-to-main` pipeline defined as Pipeline-as-Code in each demo application repository, e.g. [redhat-ads-tech/wire-transfer-svc/.tekton](https://github.com/redhat-ads-tech/wire-transfer-svc/tree/v2-main/.tekton).

The pipeline structure:

```
fetch-source
  → verify-dependency-signatures    (resolves deps, verifies sigs, writes JSON report)
    → run-tests
      → maven-build
        → build-image               (buildah → Nexus OCI)
          → attest-dependency-report (cosign attest the report onto the image)
          → generate-upload-sbom
            → promote-to-deployment-repo
```

#### Custom Predicate Structure

Predicate type: `https://lightwell.redhat.com/dependency-signatures/v1`

```json
{
  "metadata": {
    "repo_url": "https://gitlab.example.com/acme-9xhds/wire-transfer-audit",
    "commit_sha": "3bbbee2c862a995421db1fbe615cb1b13700c288",
    "commit_title": "v1.0-build",
    "timestamp": "2026-12-18T22:11:44Z"
  },
  "dependencies": [
    {
      "gav": "com.fasterxml.jackson.core:jackson-databind:2.21.2",
      "type": "maven-central",
      "signature": "pgp-asc",
      "status": "integrity_and_identity"
    },
    {
      "gav": "org.json:json:20220320.0.0.rhlw-00003",
      "type": "lightwell",
      "signature": "sigstore-provenance",
      "status": "integrity_and_identity"
    }
  ],
  "summary": {
    "total": 224,
    "maven_central": {
      "total": 223,
      "integrity_and_identity": 109,
      "integrity_only": 102,
      "missing_signature": 12,
      "failed": 0
    },
    "lightwell": {
      "total": 1,
      "integrity_and_identity": 1,
      "missing_signature": 0,
      "failed": 0
    }
  }
}
```

#### Dependency Status Values

| Status | Meaning |
|--------|---------|
| `integrity_and_identity` | Signature valid AND signing key verified against the trusted PGP keys ConfigMap (or sigstore provenance verified) |
| `integrity_only` | Signature structurally valid (artifact hasn't been modified since signing) but the signing key is not in the trusted keys ConfigMap |
| `missing` | No signature file available for this dependency |
| `failed` | Bad signature — artifact may have been tampered with |

#### Dependency Types

| Type | Signature Mechanism | Verification Method |
|------|-------------------|---------------------|
| `maven-central` | PGP `.asc` detached signatures | GPG verify via `--status-fd` (GOODSIG/NO_PUBKEY/BADSIG) |
| `lightwell` | Sigstore `.provenance.sigstore.json` bundles | `cosign verify-blob-attestation` against signing key |

### SBOM (CycloneDX)

The CycloneDX SBOM attestation is generated by the `attest-sbom` pipeline task, which runs `syft` to scan the built container image and then attests the resulting CycloneDX JSON onto the image using `cosign attest --type cyclonedx`.

The SBOM tab displays:
- **Build Context**: component name, format/version, repository, commit, signer certificate
- **SBOM Summary**: libraries, files, licensed components, unique license types — extracted from the CycloneDX `components` array
- **Image metadata**: base image name and description from `syft:image:labels:name` (or `org.opencontainers.image.title`) and `syft:image:labels:summary` (or `org.opencontainers.image.description`)

SBOM payloads are large (2+ MB). The JSON tree rendering is deferred behind a "Render raw attestation" button to avoid browser slowdown.

## TPA (Trusted Profile Analyzer) Integration

The SBOM tab provides a deep link to the same SBOM stored in Red Hat Trusted Profile Analyzer (TPA). Since TPA assigns its own internal IDs to SBOMs, the app resolves the link at runtime via the TPA API.

### Resolution Flow

```
Attestation-Viewer                    Keycloak                TPA
      |                                  |                     |
      |-- client_credentials grant ----->|                     |
      |<-- access_token ----------------|                     |
      |                                                        |
      |-- GET /api/v3/sbom?q=document_id~{serialNumber} ----->|
      |<-- { items: [{ id: "urn:uuid:..." }] } ---------------|
      |                                                        |
      |-- construct link: /sboms/{id} ----------------------->|
```

1. The CycloneDX SBOM contains a `serialNumber` field (e.g. `urn:uuid:d5564311-...`)
2. The backend acquires an access token from Keycloak using the `tpa-cli` client (client_credentials grant)
3. It searches TPA via `GET /api/v3/sbom?q=document_id~{serialNumber}` — a field-specific contains filter on the TPA document_id
4. TPA returns the SBOM with its assigned `id` (e.g. `urn:uuid:01a2acaf-...`)
5. The frontend constructs the deep link: `{tpaUiUrl}/sboms/{id}`

### Configuration

The TPA integration requires these additional config properties:

| Property | Env Var | Description |
|----------|---------|-------------|
| `attestation-viewer.tpa.ui-url` | `ATTESTATION_VIEWER_TPA_UI_URL` | TPA UI base URL |
| `attestation-viewer.tpa.api-url` | `ATTESTATION_VIEWER_TPA_API_URL` | TPA API base URL |
| `attestation-viewer.tpa.keycloak-url` | `ATTESTATION_VIEWER_TPA_KEYCLOAK_URL` | Keycloak realm URL for token acquisition |
| `attestation-viewer.tpa.client-id` | `ATTESTATION_VIEWER_TPA_CLIENT_ID` | Keycloak client ID (default: `tpa-cli`) |
| `attestation-viewer.tpa.client-secret` | `ATTESTATION_VIEWER_TPA_CLIENT_SECRET` | Keycloak client secret (from `oidc-cli` secret in `tpa-{guid}` namespace) |

The client secret should be stored in a Kubernetes Secret, not the ConfigMap.
