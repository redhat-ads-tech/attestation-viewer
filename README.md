# Attestation Viewer

A web application for browsing and verifying cryptographic attestations on container images in an OCI registry. Built for the Lightwell Patch to Production workshop to visualise Tekton Chains SLSA provenance, cosign signatures, and custom dependency signature verification reports.

![Image List](docs/screenshots/01-image-list.png)

## What It Does

1. **Lists container images** from a Nexus OCI registry, filtering out cosign-internal attestation tags
2. **Enumerates OCI referrers** (attestations and signatures) attached to each image via the `sha256-*` attestation index tag
3. **Decodes sigstore bundles** to extract in-toto statement payloads, signer identity from Fulcio certificates, and Rekor transparency log indices
4. **Renders SLSA provenance** attestations (TaskRun and PipelineRun) with build type, signer, date, and summary cards showing task count, duration, materials, and results
5. **Displays SBOM attestations** (CycloneDX/SPDX) with summary statistics for libraries, files, licensed components, and unique license types
6. **Visualises dependency signature reports** with summary statistics, filterable dependency table, and status tooltips
7. **Verifies signatures on demand** by shelling out to `cosign verify-attestation` — checking the certificate chain against the Fulcio root and the Rekor transparency log
8. **Links to Rekor search UI** for verified attestations, allowing inspection of the immutable signing event record

## Screenshots

### Image Detail with OCI Referrers

![Image Detail](docs/screenshots/02-image-detail.png)

### SLSA Provenance

![SLSA Provenance](docs/screenshots/03-slsa-provenance.png)

### SBOM (CycloneDX)

![SBOM](docs/screenshots/06-sbom.png)

### Dependency Signature Verification Report

![Dependency Signatures](docs/screenshots/05-dependency-signatures.png)

### System Information

![Info Modal](docs/screenshots/04-info-modal.png)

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

All tenant-specific configuration is in `deploy/configmap.yaml`:

| Key | Description |
|-----|-------------|
| `ATTESTATION_VIEWER_REGISTRY_HOST` | Nexus OCI registry hostname |
| `ATTESTATION_VIEWER_REGISTRY_SCHEME` | Registry URL scheme (`https`) |
| `ATTESTATION_VIEWER_COSIGN_TUF_MIRROR` | TUF mirror URL for cosign trust root |
| `ATTESTATION_VIEWER_REKOR_UI_URL` | Rekor search UI URL |

For per-tenant deployment via ArgoCD, create one ConfigMap per tenant with the appropriate registry host.

## API Endpoints

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/api/images` | List all image repositories and their tags |
| `GET` | `/api/referrers/{repo}/{digest}` | List OCI referrers for an image |
| `GET` | `/api/attestations/{repo}/{digest}` | Decoded attestation payloads with signer metadata |
| `POST` | `/api/verify/{repo}/{digest}?type=...` | Cryptographic verification via cosign |
| `GET` | `/api/info` | System info (cosign version, TAS endpoints) |
| `GET` | `/api/config` | Frontend configuration |
| `GET` | `/q/health/live` | Liveness probe |
| `GET` | `/q/health/ready` | Readiness probe |

## Documentation

- [Architecture](docs/ARCHITECTURE.md) — data flow, cosign init container pattern, directory structure
- [Multi-tenant Auth Plan](docs/multi-tenant-auth-plan.md) — future Keycloak authentication and multi-tenant support
