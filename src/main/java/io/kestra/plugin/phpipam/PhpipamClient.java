package io.kestra.plugin.phpipam;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.kestra.core.http.HttpRequest;
import io.kestra.core.http.HttpResponse;
import io.kestra.core.http.client.HttpClient;
import io.kestra.core.http.client.configurations.HttpConfiguration;
import io.kestra.core.runners.RunContext;
import io.kestra.core.serializers.JacksonMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Thin HTTP wrapper for the phpIPAM REST API, built on Kestra's internal HTTP client.
 * <p>
 * Responsibilities:
 * <ul>
 *   <li>Prepends the base URL + {@code /api/{appId}/} prefix to every path.</li>
 *   <li>Injects the resolved auth header (static App token or user session token).</li>
 *   <li>Unwraps the phpIPAM JSON envelope and raises {@link PhpipamApiException}
 *       on {@code success:false} or non-2xx HTTP status codes.</li>
 *   <li>Routes every call through the {@link HttpConfiguration} it is given (proxy, TLS, timeouts).
 *       That configuration must set {@code allowFailed(true)} so status handling stays here.</li>
 * </ul>
 * One client instance is created per task run and should not be shared across runs.
 */
public class PhpipamClient implements AutoCloseable {

    private static final ObjectMapper MAPPER = JacksonMapper.ofJson();
    private static final String JSON = "application/json";

    private final HttpClient httpClient;
    private final String basePrefix;
    private final String resolvedToken;
    private final String proxyEndpoint;

    /**
     * @param runContext    run context used to render the configuration
     * @param baseUrl       root URL of the phpIPAM instance, e.g. {@code https://ipam.example.com}
     * @param appId         application ID segment, e.g. {@code myapp}
     * @param token         resolved authentication token (App token or session token)
     * @param configuration HTTP configuration (proxy, TLS, timeouts)
     */
    public PhpipamClient(RunContext runContext, String baseUrl, String appId, String token,
                         HttpConfiguration configuration) throws Exception {
        this.basePrefix = stripTrailingSlash(baseUrl) + "/api/" + appId;
        this.resolvedToken = token;
        this.proxyEndpoint = proxyEndpoint(runContext, configuration);
        this.httpClient = new HttpClient(runContext, configuration);
    }

    /**
     * Acquires a session token from {@code POST /api/{appId}/user/} using Basic auth.
     * Returns the token string only; callers construct the client afterwards.
     */
    public static String acquireSessionToken(RunContext runContext, String baseUrl, String appId,
                                             String username, String password,
                                             HttpConfiguration configuration) throws Exception {
        var prefix = stripTrailingSlash(baseUrl) + "/api/" + appId + "/user/";
        var credentials = Base64.getEncoder().encodeToString(
            (username + ":" + password).getBytes(StandardCharsets.UTF_8));
        var proxyEndpoint = proxyEndpoint(runContext, configuration);

        try (var client = new HttpClient(runContext, configuration)) {
            var request = HttpRequest.of(URI.create(prefix), "POST", null,
                Map.of("Authorization", List.of("Basic " + credentials)));

            var response = execute(client, request, proxyEndpoint);
            var status = response.getStatus().getCode();
            if (status < 200 || status >= 300) {
                throw new PhpipamApiException(status, "Failed to acquire session token: "
                    + "unexpected HTTP status " + status + " from " + prefix);
            }

            var envelope = parseEnvelope(response, prefix,
                new TypeReference<PhpipamEnvelope<Map<String, Object>>>() {});

            if (!envelope.isSuccess()) {
                throw new PhpipamApiException(envelope.getCode(),
                    "Failed to acquire session token: " + envelope.getMessage());
            }

            var data = envelope.getData();
            var token = data.get("token");
            if (token == null) {
                throw new PhpipamApiException(200, "Session token missing from login response");
            }
            return token.toString();
        }
    }

    public <T> T get(String path, TypeReference<PhpipamEnvelope<T>> type) throws Exception {
        return sendRaw(buildRequest("GET", path, null), type).getData();
    }

    public <T> T post(String path, Object body, TypeReference<PhpipamEnvelope<T>> type) throws Exception {
        return sendRaw(buildRequest("POST", path, body), type).getData();
    }

    /**
     * POST for resource creation: returns the top-level {@code id} from the response envelope.
     * phpIPAM places the new resource's numeric id there on HTTP 201, not inside {@code data}.
     */
    public String postCreate(String path, Object body) throws Exception {
        var envelope = sendRaw(buildRequest("POST", path, body), new TypeReference<PhpipamEnvelope<Object>>() {});
        return envelope.getId();
    }

    public <T> T patch(String path, Object body, TypeReference<PhpipamEnvelope<T>> type) throws Exception {
        return sendRaw(buildRequest("PATCH", path, body), type).getData();
    }

    public void delete(String path) throws Exception {
        var response = execute(httpClient, buildRequest("DELETE", path, null), proxyEndpoint);
        if (response.getStatus().getCode() == 404) {
            throw new PhpipamApiException(404, "Resource not found at " + path);
        }
        var envelope = parseEnvelope(response, path, new TypeReference<PhpipamEnvelope<Object>>() {});
        if (!envelope.isSuccess()) {
            throw new PhpipamApiException(envelope.getCode(), envelope.getMessage());
        }
    }

    @Override
    public void close() throws IOException {
        httpClient.close();
    }

    private HttpRequest buildRequest(String method, String path, Object body) throws IOException {
        var uri = URI.create(basePrefix + "/" + stripLeadingSlash(path));
        // phpIPAM reads credentials exclusively from the "token" header ($_SERVER['HTTP_TOKEN'])
        // for both static app-code tokens and user session tokens — no X-App-Token header exists.
        var headers = Map.of("token", List.of(resolvedToken));
        var requestBody = body == null ? null : HttpRequest.StringRequestBody.builder()
            .content(MAPPER.writeValueAsString(body))
            .charset(StandardCharsets.UTF_8)
            .contentType(JSON)
            .build();
        return HttpRequest.of(uri, method, requestBody, headers);
    }

    private <T> PhpipamEnvelope<T> sendRaw(HttpRequest request,
                                           TypeReference<PhpipamEnvelope<T>> type) throws Exception {
        var response = execute(httpClient, request, proxyEndpoint);
        var status = response.getStatus().getCode();

        if (status == 404) {
            throw new PhpipamApiException(404, "Resource not found: " + request.getUri().getPath());
        }
        if (status < 200 || status >= 300) {
            throw new PhpipamApiException(status, "Unexpected HTTP status " + status
                + " for " + request.getUri().getPath());
        }

        var envelope = parseEnvelope(response, request.getUri().getPath(), type);
        if (!envelope.isSuccess()) {
            throw new PhpipamApiException(envelope.getCode(), envelope.getMessage());
        }
        return envelope;
    }

    // Core HttpClient returns a null body when the response has no entity (204, or a bare 2xx from a proxy).
    private static <T> PhpipamEnvelope<T> parseEnvelope(HttpResponse<String> response, String path,
                                                        TypeReference<PhpipamEnvelope<T>> type) throws Exception {
        var body = response.getBody();
        if (body == null || body.isBlank()) {
            throw new PhpipamApiException(response.getStatus().getCode(),
                "Empty response from phpIPAM API for " + path + ", check baseUrl and the proxy");
        }
        return MAPPER.readValue(body, type);
    }

    private static HttpResponse<String> execute(HttpClient client, HttpRequest request,
                                                String proxyEndpoint) throws Exception {
        var response = client.request(request, String.class);
        if (proxyEndpoint != null && response.getStatus().getCode() == 407) {
            throw proxyAuthFailed(proxyEndpoint);
        }
        return response;
    }

    private static PhpipamApiException proxyAuthFailed(String proxyEndpoint) {
        return new PhpipamApiException(407, "Proxy authentication failed at " + proxyEndpoint
            + " — check the proxy username and password");
    }

    private static String proxyEndpoint(RunContext runContext, HttpConfiguration configuration) throws Exception {
        var proxy = configuration.getProxy();
        if (proxy == null || proxy.getAddress() == null) {
            return null;
        }
        var rAddress = runContext.render(proxy.getAddress()).as(String.class).orElse(null);
        if (rAddress == null || rAddress.isEmpty()) {
            return null;
        }
        var rPort = runContext.render(proxy.getPort()).as(Integer.class).orElse(null);
        return rPort == null ? rAddress : rAddress + ":" + rPort;
    }

    private static String stripTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private static String stripLeadingSlash(String s) {
        return s.startsWith("/") ? s.substring(1) : s;
    }
}
