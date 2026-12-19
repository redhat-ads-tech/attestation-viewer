package com.redhat.lightwell.attestation.rest;

import io.vertx.ext.web.Router;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;

/**
 * SPA routing filter that redirects non-API, non-static-file requests to {@code index.html}.
 *
 * <p>The React frontend uses client-side routing. When a user navigates to a deep link
 * (e.g. {@code /images/wire-transfer-audit}) and refreshes, the server must serve
 * {@code index.html} instead of returning 404. This filter intercepts such requests
 * and reroutes them to the root, where Quarkus serves the static {@code index.html}
 * from {@code META-INF/resources/}.
 *
 * <p>Requests to {@code /api/*}, {@code /q/*} (Quarkus dev UI / health), and paths
 * containing a dot (static assets like {@code .js}, {@code .css}) are passed through.
 */
/** Routes non-API, non-static-asset paths to index.html for React SPA client-side routing. */
@ApplicationScoped
public class SpaRoutingFilter {

    public void init(@Observes Router router) {
        router.get("/*").handler(ctx -> {
            String path = ctx.normalizedPath();
            if (!path.startsWith("/api/") && !path.startsWith("/q/") &&
                !path.contains(".") && !path.equals("/")) {
                ctx.reroute("/");
            } else {
                ctx.next();
            }
        });
    }
}
