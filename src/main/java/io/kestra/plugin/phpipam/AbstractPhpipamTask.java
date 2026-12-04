package io.kestra.plugin.phpipam;

import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.http.client.configurations.SslOptions;
import io.kestra.core.http.client.configurations.TimeoutConfiguration;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.*;
import lombok.experimental.SuperBuilder;

import java.net.Proxy;
import java.time.Duration;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractPhpipamTask extends Task {

    @Schema(
        title = "Base URL of the phpIPAM instance",
        description = "Root URL of the phpIPAM instance, e.g. `https://ipam.example.com`. No trailing slash needed."
    )
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> baseUrl;

    @Schema(
        title = "Application ID",
        description = """
            The API application identifier configured in phpIPAM under Administration → API.
            It appears in the path segment `/api/{appId}/`.
            """
    )
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> appId;

    @Schema(
        title = "Authentication",
        description = """
            Provide either `appToken` for static App-token authentication,
            or `username` + `password` to obtain a per-run session token.
            Supplying both, or neither, raises a validation error.
            """
    )
    @NotNull
    @PluginProperty(group = "connection")
    private PhpipamAuthentication auth;

    @Schema(
        title = "Disable TLS certificate validation",
        description = """
            Set to `true` to trust all TLS certificates, including self-signed ones.
            Intended for development or internal deployments only.
            """
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<Boolean> insecureTls = Property.ofValue(false);

    @Schema(
        title = "Proxy configuration",
        description = """
            Route all phpIPAM calls, including the session-token login, through a proxy.
            Set `address` and `port`, plus `username` and `password` if the proxy requires Basic authentication.
            `type` defaults to `HTTP` when `address` is set; `SOCKS` is not supported.
            When omitted, no proxy is configured by the plugin; on Kestra 2.0.12+ the server's
            `kestra.tasks.http.use-system-proxy` setting may still apply.
            """
    )
    @PluginProperty(group = "connection")
    private ProxyConfiguration proxy;

    public PhpipamClient buildClient(RunContext runContext) throws Exception {
        return buildClient(runContext, baseUrl, appId, auth, insecureTls, proxy);
    }

    public static PhpipamClient buildClient(RunContext runContext,
                                            Property<String> baseUrl,
                                            Property<String> appId,
                                            PhpipamAuthentication auth,
                                            Property<Boolean> insecureTls,
                                            ProxyConfiguration proxy) throws Exception {
        var rBaseUrl = runContext.render(baseUrl).as(String.class)
            .orElseThrow(() -> new IllegalArgumentException("baseUrl is required"));
        var rAppId = runContext.render(appId).as(String.class)
            .orElseThrow(() -> new IllegalArgumentException("appId is required"));
        var rInsecureTls = runContext.render(insecureTls).as(Boolean.class).orElse(false);

        if (!rAppId.matches("[a-zA-Z0-9_-]+")) {
            throw new IllegalArgumentException(
                "appId must contain only alphanumeric characters, hyphens, and underscores");
        }

        if (rBaseUrl.startsWith("http://")) {
            runContext.logger().warn(
                "baseUrl uses plain HTTP — credentials are transmitted unencrypted.");
        }

        if (rInsecureTls) {
            runContext.logger().warn(
                "insecureTls is enabled — TLS certificate validation is disabled. Do not use in production.");
        }

        var configuration = httpConfiguration(runContext, rInsecureTls, proxy);

        var appToken = auth.getAppToken();
        var username = auth.getUsername();
        var password = auth.getPassword();

        boolean hasAppToken = appToken != null
            && runContext.render(appToken).as(String.class).map(s -> !s.isBlank()).orElse(false);
        boolean hasUserPass = username != null && password != null
            && runContext.render(username).as(String.class).map(s -> !s.isBlank()).orElse(false)
            && runContext.render(password).as(String.class).map(s -> !s.isBlank()).orElse(false);

        if (hasAppToken && hasUserPass) {
            throw new IllegalArgumentException(
                "phpIPAM auth: provide either appToken OR username+password, not both");
        }
        if (!hasAppToken && !hasUserPass) {
            throw new IllegalArgumentException(
                "phpIPAM auth: provide either appToken or username+password");
        }

        String token;
        if (hasAppToken) {
            token = runContext.render(appToken).as(String.class).orElseThrow();
        } else {
            var rUsername = runContext.render(username).as(String.class).orElseThrow();
            var rPassword = runContext.render(password).as(String.class).orElseThrow();
            token = PhpipamClient.acquireSessionToken(runContext, rBaseUrl, rAppId, rUsername, rPassword, configuration);
        }

        return new PhpipamClient(runContext, rBaseUrl, rAppId, token, configuration);
    }

    private static HttpConfiguration httpConfiguration(RunContext runContext, boolean insecureTls,
                                                       ProxyConfiguration proxy) throws Exception {
        var builder = HttpConfiguration.builder()
            .timeout(TimeoutConfiguration.builder()
                .connectTimeout(Property.ofValue(Duration.ofSeconds(30)))
                .readIdleTimeout(Property.ofValue(Duration.ofSeconds(30)))
                .build())
            .followRedirects(Property.ofValue(false))
            .allowFailed(Property.ofValue(true));

        // Core enables trust-all as soon as insecureTrustAllCertificates is non-null, even when false.
        if (insecureTls) {
            builder.ssl(SslOptions.builder().insecureTrustAllCertificates(Property.ofValue(true)).build());
        }

        if (proxy != null) {
            var rType = runContext.render(proxy.getType()).as(Proxy.Type.class).orElse(Proxy.Type.DIRECT);
            if (rType == Proxy.Type.SOCKS) {
                throw new IllegalArgumentException(
                    "proxy.type SOCKS is not supported by the phpIPAM plugin; use HTTP");
            }
            // Core defaults the type to DIRECT, which cannot be combined with an address.
            builder.proxy(rType == Proxy.Type.DIRECT && proxy.getAddress() != null
                ? proxy.toBuilder().type(Property.ofValue(Proxy.Type.HTTP)).build()
                : proxy);
        }
        return builder.build();
    }
}
