package org.agentos.webpreview;

/** Common restrictions for offline WebViews. Each host separately authorizes its own scripts. */
public final class WebSandbox {
    private WebSandbox() {}
    public static final String POLICY = "default-src 'none'; style-src 'self' 'unsafe-inline'; "
            + "connect-src 'none'; worker-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; "
            + "form-action 'none'; frame-ancestors 'none'; sandbox allow-scripts allow-same-origin";
}
