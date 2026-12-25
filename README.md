# Attestation Viewer

A web application for browsing and verifying cryptographic attestations on container images in an OCI registry. Built for the Lightwell Patch to Production workshop to visualise Tekton Chains SLSA provenance, cosign image signatures, CycloneDX SBOMs, and custom dependency signature verification reports.

![Image List](docs/screenshots/01-image-list.png)

## What It Does

1. **Lists container images** from a Nexus OCI registry, filtering out cosign-internal attestation tags
2. **Enumerates OCI referrers** (attestations and signatures) attached to each image via the `sha256-*` attestation index tag
3. **Decodes sigstore bundles** to extract in-toto statement payloads, signer identity from Fulcio certificates, and Rekor transparency log indices
4. **Displays cosign image signatures** with signer identity, OIDC issuer, and on-demand signature verification via `cosign verify`
5. **Renders SLSA provenance** attestations (TaskRun and PipelineRun) with summary cards showing task count, duration, materials, and results
6. **Displays SBOM attestations** (CycloneDX/SPDX) with summary statistics for libraries, files, licensed components, and unique license types — with deep-link to Trusted Profile Analyzer (TPA)
7. **Visualises dependency signature reports** with summary statistics, filterable dependency table, and status tooltips
8. **Verifies signatures on demand** by shelling out to `cosign verify-attestation` or `cosign verify` — checking the certificate chain against the Fulcio root and the Rekor transparency log
9. **Links to Rekor search UI** for verified attestations, allowing inspection of the immutable signing event record

## Screenshots

### Image Detail with OCI Referrers

![Image Detail](docs/screenshots/02-image-detail.png)

### Cosign Image Signature

![Cosign Signature](docs/screenshots/03-cosign-signature.png)

### SLSA Provenance

![SLSA Provenance](docs/screenshots/04-slsa-provenance.png)

### SBOM (CycloneDX) with TPA Deep Link

![SBOM](docs/screenshots/05-sbom.png)

### Dependency Signature Verification Report

![Dependency Signatures](docs/screenshots/06-dependency-signatures.png)

### System Information

![Info Modal](docs/screenshots/07-info-modal.png)

## Technology Stack

| Layer | Technology |
|-------|-----------|
| Backend | Quarkus 3.40 (Java 21) |
| Frontend | React 18 + Vite + PatternFly 6 |
| Signing verification | cosign CLI (subprocess) |
| Container | Multi-stage Containerfile (UBI 9) |

## Building

### Prerequisites

- Java 21+, Maven 3.9+
- Node 20+, npm 10+
- cosign (for verification features)
- podman (for container builds)

### Local Development

```bash
# Build the frontend (outputs to src/main/resources/META-INF/resources/)
cd frontend && npm install --legacy-peer-deps && npm run build && cd ..

# Start Quarkus in dev mode (live reload)
mvn quarkus:dev
```

The app starts at http://localhost:8080. The frontend dev server (port 3000) proxies API calls to the Quarkus backend.

### Container Image

The pre-built image is available at:

```
quay.io/tssc_demos/attestation-viewer:latest
```

### Container Build

```bash
# Build with podman (multi-stage: Node → Maven → UBI JRE runtime)
podman build -t quay.io/tssc_demos/attestation-viewer:latest -f Containerfile .

# Push to registry
podman push quay.io/tssc_demos/attestation-viewer:latest
```

## Deploying to OpenShift

```bash
# Apply the ConfigMap (edit values for your tenant/cluster first)
oc apply -f deploy/configmap.yaml

# Apply the deployment (namespace, SA, RBAC, Deployment, Service, Route)
oc apply -f deploy/deployment.yaml
```

The deployment uses an init container to fetch the cosign binary from the cluster's Trusted Artifact Signer CLI server at pod startup. See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for details.

### Configuration

All tenant-specific configuration is managed via ConfigMap and Secrets. For per-tenant deployment via ArgoCD, create one set per tenant with the appropriate values.

**ConfigMap** (`deploy/configmap.yaml`):

| Key | Description | Example |
|-----|-------------|---------|
| `ATTESTATION_VIEWER_REGISTRY_HOST` | Nexus OCI registry hostname | `nexus-oci-2h5bb.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_REGISTRY_SCHEME` | Registry URL scheme | `https` |
| `ATTESTATION_VIEWER_COSIGN_TUF_MIRROR` | TUF mirror URL for cosign trust root | `https://tuf-trusted-artifact-signer.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_REKOR_UI_URL` | Rekor search UI URL (for log index links) | `https://rekor-search-ui-trusted-artifact-signer.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_TPA_UI_URL` | TPA UI base URL (for SBOM deep links) | `https://tpa-2h5bb.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_TPA_API_URL` | TPA API base URL (for SBOM lookup) | `https://tpa-2h5bb.apps.ocp.example.com` |
| `ATTESTATION_VIEWER_TPA_KEYCLOAK_URL` | Keycloak realm URL for TPA token | `https://sso.apps.ocp.example.com/realms/sso` |
| `ATTESTATION_VIEWER_TPA_CLIENT_ID` | Keycloak client ID for TPA API access | `tpa-cli` |

**Secret** (for TPA API authentication):

| Key | Description | Source |
|-----|-------------|--------|
| `ATTESTATION_VIEWER_TPA_CLIENT_SECRET` | Keycloak client secret for `tpa-cli` | From `oidc-cli` secret in `tpa-{guid}` namespace |

**Runtime env vars** (not in ConfigMap — set directly in Deployment):

| Key | Description |
|-----|-------------|
| `HOME` | Set to `/tmp` for cosign TUF cache writability |
| `ATTESTATION_VIEWER_COSIGN_BIN` | Path to cosign binary (from init container) |

## API Endpoints

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/api/images` | List all image repositories and their tags |
| `GET` | `/api/referrers/{repo}/{digest}` | List OCI referrers for an image |
| `GET` | `/api/attestations/{repo}/{digest}` | Decoded attestation payloads with signer metadata |
| `POST` | `/api/verify/{repo}/{digest}?type=...` | Cryptographic attestation verification via cosign |
| `POST` | `/api/verify-signature/{repo}/{digest}` | Cryptographic image signature verification via cosign |
| `GET` | `/api/tpa-link?serialNumber=...` | Resolve TPA deep link for an SBOM by its CycloneDX serialNumber |
| `GET` | `/api/info` | System info (cosign version, TAS endpoints) |
| `GET` | `/api/config` | Frontend configuration |
| `GET` | `/q/health/live` | Liveness probe |
| `GET` | `/q/health/ready` | Readiness probe |

## Documentation

- [Architecture](docs/ARCHITECTURE.md) — data flow, cosign init container pattern, directory structure
- [Multi-tenant Auth Plan](docs/multi-tenant-auth-plan.md) — future Keycloak authentication and multi-tenant support
