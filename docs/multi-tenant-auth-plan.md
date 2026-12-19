# Attestation Viewer — Keycloak Auth + Multi-Tenant Support

## Context

The attestation-viewer currently serves a single hardcoded tenant's Nexus registry with no authentication. We need to add Keycloak OIDC login so it knows the user, resolve the tenant's Nexus registry from the authenticated username, and support admin users who can pick any tenant.

## Already Implemented

The following items from the original plan are done:

- **Info endpoint** (`GET /api/info`) — returns cosign version, registry, TAS endpoints
- **Info icon** in the masthead — opens a modal showing system information
- **CosignRunner.getVersion()** — parses `GitVersion` from `cosign version` output
- **ConfigMap** (`deploy/configmap.yaml`) — tenant-specific config extracted from Deployment env vars
- **Deployment uses `envFrom: configMapRef`** — only runtime-specific env vars remain inline

## Architecture Overview

```
Browser → Keycloak login (PKCE) → Bearer token → Quarkus OIDC validates JWT
  → TenantRequestFilter extracts preferred_username from JWT
  → "user-9xhds" → tenant GUID "9xhds" → registry "nexus-oci-9xhds.{domain}"
  → "admin" → no GUID → frontend shows tenant selector → X-Tenant-GUID header
```

## Cluster Environment

- Keycloak: `https://sso.apps.ocp.kjgdq.sandbox2980.opentlc.com`, realm `sso`, namespace `keycloak`
- No `trusted-artifact-signer` or `attestation-viewer` OIDC client exists yet — must be created
- 4 tenants: 9xhds, nzd7k, vcmqp, xkh8m
- Username pattern: `user-{guid}` → tenant `{guid}`, nexus namespace `lightwell-nexus-{guid}`
- Admin user: `admin` (no tenant GUID in username)
- `nexus-admin-secret` in each `lightwell-nexus-{guid}` namespace, keys: `user`, `password`

## Phase 1: Backend — Dependencies & Models

**pom.xml** — add:
- `io.quarkus:quarkus-oidc` (JWT validation)
- `io.quarkus:quarkus-kubernetes-client` (list namespaces, read secrets)

**New model: `TenantInfo.java`** — record with `guid`, `registryHost`, `nexusNamespace`

## Phase 2: Backend — Multi-Tenant Refactoring

**New: `TenantContext.java`** (`@RequestScoped`)
- Holds resolved `registryHost`, `registryScheme`, `tenantGuid` for the current request
- Set by filter, consumed by services

**New: `TenantService.java`** (`@ApplicationScoped`)
- `resolveGuid(username)`: regex `^user-(.+)$` → extract GUID, else null
- `buildRegistryHost(guid)`: `nexus-oci-{guid}.{apps-domain}`
- `listTenants()`: K8s client lists namespaces matching `lightwell-nexus-*`
- `getNexusCredentials(guid)`: reads `nexus-admin-secret` from `lightwell-nexus-{guid}` namespace
- Injects `KubernetesClient` and `@ConfigProperty attestation-viewer.apps-domain`

**New: `TenantRequestFilter.java`** (`@Provider`, `ContainerRequestFilter`)
- Skips `/api/config`, `/api/tenants`, `/api/info`, `/q/*`
- Reads `preferred_username` from `SecurityIdentity`/`JsonWebToken`
- Checks `X-Tenant-GUID` header (admin flow)
- Populates `TenantContext`

**Refactor: `OciRegistryClient.java`**
- Remove `@ConfigProperty registryHost` and `registryScheme` fields
- Inject `TenantContext` instead
- Replace all `registryHost` references with `tenantContext.getRegistryHost()`
- HttpClient stays singleton (stateless re: host)

**Refactor: `AttestationService.java`**
- Remove `@ConfigProperty registryHost` field
- Inject `TenantContext`, use it to build cosign image refs

## Phase 3: Backend — Auth Configuration & New Endpoints

**application.properties** — add:
```properties
quarkus.oidc.auth-server-url=${attestation-viewer.keycloak.url}/realms/${attestation-viewer.keycloak.realm}
quarkus.oidc.client-id=${attestation-viewer.keycloak.client-id}
quarkus.oidc.application-type=service
quarkus.oidc.token.issuer=any

quarkus.http.auth.permission.health.paths=/q/*
quarkus.http.auth.permission.health.policy=permit
quarkus.http.auth.permission.config.paths=/api/config
quarkus.http.auth.permission.config.policy=permit
quarkus.http.auth.permission.api.paths=/api/*
quarkus.http.auth.permission.api.policy=authenticated

attestation-viewer.apps-domain=apps.ocp.kjgdq.sandbox2980.opentlc.com
attestation-viewer.keycloak.url=https://sso.apps.ocp.kjgdq.sandbox2980.opentlc.com
attestation-viewer.keycloak.realm=sso
attestation-viewer.keycloak.client-id=attestation-viewer
```

Remove: `attestation-viewer.registry.host` (now per-tenant, resolved at runtime)

**New endpoints in `AttestationResource.java`:**
- `GET /api/tenants` — returns `List<TenantInfo>` (requires auth, no tenant needed)
- `GET /api/me` — returns username, tenant GUID, isAdmin from JWT
- Expand `GET /api/config` — add keycloakUrl, realm, clientId (unauthenticated)

## Phase 4: Frontend — Keycloak Integration

**package.json** — add `keycloak-js`

**New: `auth.ts`** — Keycloak init with `login-required` + PKCE, token refresh interval

**New: `AuthContext.tsx`** — React context providing keycloak instance, username, tenantGuid, isAdmin, logout, setTenantGuid

**New: `api.ts`** — authenticated fetch wrapper adding Bearer token + X-Tenant-GUID header

**Update `main.tsx`** — init Keycloak before rendering, wrap App in AuthProvider

**Update all fetch calls** in App.tsx, ImageDetail.tsx, AttestationView.tsx, ReferrerList.tsx, DependencyReportView.tsx — use authenticated fetch wrapper

## Phase 5: Frontend — UI Features

**Update: `UserDropdown.tsx`** — replace the info icon with a PatternFly Dropdown showing username, with "Info" and "Logout" menu items. Info opens the existing InfoModal. Logout calls `keycloak.logout()`.

**New: `TenantSelector.tsx`** — Card shown when isAdmin && no tenant selected, fetches `/api/tenants`, renders clickable cards per tenant

**Update `App.tsx`:**
- Replace info icon button with UserDropdown in masthead
- If isAdmin && no tenantGuid → render TenantSelector
- Otherwise → render ImageList (existing flow)

## Phase 6: Deployment

**Update `deploy/configmap.yaml`** — add Keycloak config values:
```yaml
data:
  # ... existing values ...
  ATTESTATION_VIEWER_KEYCLOAK_URL: "https://sso.apps.ocp.kjgdq.sandbox2980.opentlc.com"
  ATTESTATION_VIEWER_KEYCLOAK_REALM: "sso"
  ATTESTATION_VIEWER_KEYCLOAK_CLIENT_ID: "attestation-viewer"
  ATTESTATION_VIEWER_APPS_DOMAIN: "apps.ocp.kjgdq.sandbox2980.opentlc.com"
```

Remove: `ATTESTATION_VIEWER_REGISTRY_HOST` (now per-tenant)

**Update ClusterRole in `deploy/deployment.yaml`:**
- Add `list` on `namespaces` (discover tenants)
- Add `get` on `secrets` (read `nexus-admin-secret`)

**New: `deploy/keycloak-client.yaml`** — register `attestation-viewer` as public client in realm `sso` (PKCE, redirectUris: ["*"])

## Implementation Order

1. Backend: add quarkus-oidc + quarkus-kubernetes-client deps, TenantInfo model
2. Backend: TenantContext, TenantService, TenantRequestFilter
3. Backend: refactor OciRegistryClient + AttestationService (remove singleton registryHost)
4. Backend: OIDC auth config, /api/tenants, /api/me, expand /api/config
5. Frontend: keycloak-js, auth.ts, AuthContext, api.ts (authenticated fetch)
6. Frontend: UserDropdown (replace info icon), TenantSelector
7. Deployment: Keycloak client CR, ConfigMap updates, RBAC updates
8. Build, push, deploy, verify end-to-end

## Verification

1. `mvn compile` succeeds
2. `curl /api/images` returns 401; `curl /api/config` returns 200 with Keycloak config
3. Frontend redirects to Keycloak login
4. Login as `user-9xhds` → images from that tenant's Nexus
5. Login as `admin` → tenant selector → pick tenant → images load
6. User dropdown: username visible, Logout works, Info shows versions/endpoints
7. Cosign verify still works per-attestation
