package io.kestra.plugin.phpipam;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import io.kestra.core.http.client.HttpClientRequestException;
import io.kestra.core.http.client.configurations.ProxyConfiguration;
import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.TestsUtils;
import io.kestra.plugin.phpipam.ipam.address.NewAddressTrigger;
import io.kestra.plugin.phpipam.ipam.section.List;
import jakarta.inject.Inject;
import org.junit.jupiter.api.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLHandshakeException;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;

@KestraTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PhpipamProxyTest {

    private static final String PROXY_USER = "proxy-user";
    private static final String PROXY_PASSWORD = "proxy-s3cret";

    @Inject
    RunContextFactory runContextFactory;

    WireMockServer wireMock;
    LocalAuthProxy proxy;

    @BeforeAll
    void start() throws IOException {
        wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort().dynamicHttpsPort());
        wireMock.start();
        proxy = new LocalAuthProxy(PROXY_USER, PROXY_PASSWORD);
    }

    @AfterAll
    void stop() {
        proxy.close();
        wireMock.stop();
    }

    @BeforeEach
    void reset() {
        wireMock.resetAll();
        proxy.requests.clear();
    }

    @Test
    void appToken_goes_through_authenticated_proxy() throws Exception {
        stubSections("my-token");

        var output = sectionsTask(appToken("my-token"), proxyConfig(PROXY_USER, PROXY_PASSWORD, Proxy.Type.HTTP))
            .run(runContextFactory.of());

        assertThat(output.getSections(), hasSize(1));
        assertThat(proxy.requests, hasItems("DENIED GET /api/myapp/sections/", "AUTHED GET /api/myapp/sections/"));
    }

    @Test
    void user_password_login_goes_through_proxy_too() throws Exception {
        wireMock.stubFor(post(urlEqualTo("/api/myapp/user/"))
            .willReturn(jsonResponse(WireMockSupport.successBody("{\"token\":\"session-tok\"}"))));
        stubSections("session-tok");

        var auth = PhpipamAuthentication.builder()
            .username(Property.ofValue("admin"))
            .password(Property.ofValue("pw"))
            .build();
        var output = sectionsTask(auth, proxyConfig(PROXY_USER, PROXY_PASSWORD, Proxy.Type.HTTP))
            .run(runContextFactory.of());

        assertThat(output.getSections(), hasSize(1));
        assertThat(proxy.requests, hasItems("AUTHED POST /api/myapp/user/", "AUTHED GET /api/myapp/sections/"));
    }

    @Test
    void wrong_proxy_credentials_report_proxy_failure_without_leaking_credentials() {
        stubSections("my-token");

        var e = assertThrows(PhpipamApiException.class, () ->
            sectionsTask(appToken("my-token"), proxyConfig(PROXY_USER, "wrong-password", Proxy.Type.HTTP))
                .run(runContextFactory.of()));

        assertThat(e.getMessage(), containsString("Proxy authentication failed at localhost:" + proxy.port()));
        assertThat(e.getMessage(), not(containsString("wrong-password")));
        assertThat(e.getMessage(), not(containsString("my-token")));
        wireMock.verify(0, getRequestedFor(urlEqualTo("/api/myapp/sections/")));
    }

    @Test
    void proxy_without_type_defaults_to_http() throws Exception {
        stubSections("my-token");

        var proxyWithoutType = ProxyConfiguration.builder()
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(proxy.port()))
            .username(Property.ofValue(PROXY_USER))
            .password(Property.ofValue(PROXY_PASSWORD))
            .build();
        var output = sectionsTask(appToken("my-token"), proxyWithoutType).run(runContextFactory.of());

        assertThat(output.getSections(), hasSize(1));
        assertThat(proxy.requests, hasItem("AUTHED GET /api/myapp/sections/"));
    }

    @Test
    void no_proxy_calls_phpipam_directly() throws Exception {
        stubSections("my-token");

        var output = sectionsTask(appToken("my-token"), null).run(runContextFactory.of());

        assertThat(output.getSections(), hasSize(1));
        assertThat(proxy.requests, empty());
    }

    @Test
    void https_target_goes_through_authenticated_proxy_connect() throws Exception {
        stubSections("my-token");

        var task = List.builder()
            .id(UUID.randomUUID().toString())
            .type(List.class.getName())
            .baseUrl(Property.ofValue("https://localhost:" + wireMock.httpsPort()))
            .appId(Property.ofValue("myapp"))
            .auth(appToken("my-token"))
            .insecureTls(Property.ofValue(true))
            .proxy(proxyConfig(PROXY_USER, PROXY_PASSWORD, Proxy.Type.HTTP))
            .build();

        assertThat(task.run(runContextFactory.of()).getSections(), hasSize(1));
        assertThat(proxy.requests, hasItems(
            "DENIED CONNECT localhost:" + wireMock.httpsPort(),
            "AUTHED CONNECT localhost:" + wireMock.httpsPort()));
    }

    @Test
    void https_target_with_wrong_proxy_credentials_reports_proxy_failure() {
        stubSections("my-token");

        var task = List.builder()
            .id(UUID.randomUUID().toString())
            .type(List.class.getName())
            .baseUrl(Property.ofValue("https://localhost:" + wireMock.httpsPort()))
            .appId(Property.ofValue("myapp"))
            .auth(appToken("my-token"))
            .insecureTls(Property.ofValue(true))
            .proxy(proxyConfig(PROXY_USER, "wrong-password", Proxy.Type.HTTP))
            .build();

        var e = assertThrows(PhpipamApiException.class, () -> task.run(runContextFactory.of()));

        assertThat(e.getMessage(), containsString("Proxy authentication failed at localhost:" + proxy.port()));
        assertThat(e.getMessage(), not(containsString("wrong-password")));
    }

    @Test
    void socks_proxy_type_is_rejected() {
        var task = sectionsTask(appToken("my-token"), proxyConfig(PROXY_USER, PROXY_PASSWORD, Proxy.Type.SOCKS));

        var e = assertThrows(IllegalArgumentException.class, () -> task.run(runContextFactory.of()));

        assertThat(e.getMessage(), containsString("SOCKS is not supported"));
        assertThat(proxy.requests, empty());
    }

    @Test
    void trigger_evaluates_through_proxy() throws Exception {
        wireMock.stubFor(get(urlEqualTo("/api/myapp/subnets/10/addresses/"))
            .withHeader("token", equalTo("my-token"))
            .willReturn(jsonResponse(WireMockSupport.successListBody(
                "[{\"id\":\"1\",\"ip\":\"10.0.0.5\",\"hostname\":\"host-a\"}]"))));

        var trigger = NewAddressTrigger.builder()
            .id(UUID.randomUUID().toString())
            .type(NewAddressTrigger.class.getName())
            .baseUrl(Property.ofValue(WireMockSupport.baseUrl(wireMock)))
            .appId(Property.ofValue("myapp"))
            .auth(appToken("my-token"))
            .subnetId(Property.ofValue("10"))
            .proxy(proxyConfig(PROXY_USER, PROXY_PASSWORD, Proxy.Type.HTTP))
            .build();

        var mock = TestsUtils.mockTrigger(runContextFactory, trigger);
        var execution = trigger.evaluate(mock.getKey(), mock.getValue());

        assertThat(execution.isPresent(), is(true));
        assertThat(proxy.requests, hasItem("AUTHED GET /api/myapp/subnets/10/addresses/"));
    }

    @Test
    void self_signed_https_fails_without_insecure_tls_and_succeeds_with_it() throws Exception {
        stubSections("my-token");
        var httpsUrl = "https://localhost:" + wireMock.httpsPort();

        for (var insecureTls : new Boolean[]{null, false}) {
            var builder = List.builder()
                .id(UUID.randomUUID().toString())
                .type(List.class.getName())
                .baseUrl(Property.ofValue(httpsUrl))
                .appId(Property.ofValue("myapp"))
                .auth(appToken("my-token"));
            if (insecureTls != null) {
                builder.insecureTls(Property.ofValue(insecureTls));
            }
            var task = builder.build();
            var e = assertThrows(HttpClientRequestException.class, () -> task.run(runContextFactory.of()));
            assertThat(e.getCause(), instanceOf(SSLHandshakeException.class));
        }

        var trusting = List.builder()
            .id(UUID.randomUUID().toString())
            .type(List.class.getName())
            .baseUrl(Property.ofValue(httpsUrl))
            .appId(Property.ofValue("myapp"))
            .auth(appToken("my-token"))
            .insecureTls(Property.ofValue(true))
            .build();
        assertThat(trusting.run(runContextFactory.of()).getSections(), hasSize(1));
    }

    private void stubSections(String token) {
        wireMock.stubFor(get(urlEqualTo("/api/myapp/sections/"))
            .withHeader("token", equalTo(token))
            .willReturn(jsonResponse(WireMockSupport.successListBody("[{\"id\":\"1\",\"name\":\"Main\"}]"))));
    }

    private static ResponseDefinitionBuilder jsonResponse(String body) {
        return aResponse().withHeader("Content-Type", "application/json").withBody(body);
    }

    private static PhpipamAuthentication appToken(String token) {
        return PhpipamAuthentication.builder().appToken(Property.ofValue(token)).build();
    }

    private ProxyConfiguration proxyConfig(String username, String password, Proxy.Type type) {
        return ProxyConfiguration.builder()
            .type(Property.ofValue(type))
            .address(Property.ofValue("localhost"))
            .port(Property.ofValue(proxy.port()))
            .username(Property.ofValue(username))
            .password(Property.ofValue(password))
            .build();
    }

    private List sectionsTask(PhpipamAuthentication auth, ProxyConfiguration proxyConfiguration) {
        return List.builder()
            .id(UUID.randomUUID().toString())
            .type(List.class.getName())
            .baseUrl(Property.ofValue(WireMockSupport.baseUrl(wireMock)))
            .appId(Property.ofValue("myapp"))
            .auth(auth)
            .proxy(proxyConfiguration)
            .build();
    }

    /**
     * Minimal forward proxy bound to the loopback interface only. Answers 407 until the expected
     * Basic Proxy-Authorization arrives, then forwards plain requests or tunnels CONNECT.
     */
    static final class LocalAuthProxy implements AutoCloseable {
        final CopyOnWriteArrayList<String> requests = new CopyOnWriteArrayList<>();
        private final ServerSocket server;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final String expectedAuth;

        LocalAuthProxy(String username, String password) throws IOException {
            this.expectedAuth = "Basic " + Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
            this.server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            pool.submit(() -> {
                while (!server.isClosed()) {
                    try {
                        var client = server.accept();
                        pool.submit(() -> handle(client));
                    } catch (IOException ignored) {
                        return;
                    }
                }
            });
        }

        int port() {
            return server.getLocalPort();
        }

        private void handle(Socket client) {
            try (client) {
                var in = client.getInputStream();
                var requestLine = readLine(in);
                if (requestLine == null || requestLine.isEmpty()) {
                    return;
                }
                var headers = new StringBuilder();
                String auth = null;
                var contentLength = 0;
                String line;
                while ((line = readLine(in)) != null && !line.isEmpty()) {
                    var lower = line.toLowerCase();
                    if (lower.startsWith("proxy-authorization:")) {
                        auth = line.substring(line.indexOf(':') + 1).trim();
                    } else if (lower.startsWith("content-length:")) {
                        contentLength = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                        headers.append(line).append("\r\n");
                    } else if (!lower.startsWith("connection:") && !lower.startsWith("upgrade:") && !lower.startsWith("proxy-connection:")) {
                        headers.append(line).append("\r\n");
                    }
                }

                var parts = requestLine.split(" ");
                var method = parts[0];
                var target = parts[1];
                var out = client.getOutputStream();

                if (!expectedAuth.equals(auth)) {
                    requests.add("DENIED " + method + " " + pathOf(method, target));
                    out.write(("HTTP/1.1 407 Proxy Authentication Required\r\n"
                        + "Proxy-Authenticate: Basic realm=\"test\"\r\n"
                        + "Content-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                requests.add("AUTHED " + method + " " + pathOf(method, target));

                if ("CONNECT".equals(method)) {
                    tunnel(client, out, target);
                } else {
                    forward(in, out, method, target, headers.toString(), contentLength);
                }
            } catch (IOException ignored) {
                // test proxy: client disconnects are expected
            }
        }

        private static String pathOf(String method, String target) {
            if ("CONNECT".equals(method)) {
                return target;
            }
            var uri = URI.create(target);
            return uri.getRawPath() + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
        }

        private void forward(InputStream in, OutputStream out, String method, String target,
                             String headers, int contentLength) throws IOException {
            var uri = URI.create(target);
            try (var upstream = new Socket(InetAddress.getLoopbackAddress(), uri.getPort())) {
                var up = upstream.getOutputStream();
                up.write((method + " " + pathOf(method, target) + " HTTP/1.1\r\n" + headers
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                if (contentLength > 0) {
                    up.write(in.readNBytes(contentLength));
                }
                up.flush();
                upstream.getInputStream().transferTo(out);
                out.flush();
            }
        }

        private void tunnel(Socket client, OutputStream out, String target) throws IOException {
            var port = Integer.parseInt(target.substring(target.lastIndexOf(':') + 1));
            try (var upstream = new Socket(InetAddress.getLoopbackAddress(), port)) {
                out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                var upstreamToClient = pool.submit(() -> {
                    try {
                        upstream.getInputStream().transferTo(out);
                    } catch (IOException ignored) {
                        // closed by peer
                    }
                });
                try {
                    client.getInputStream().transferTo(upstream.getOutputStream());
                } catch (IOException ignored) {
                    // closed by peer
                }
                upstreamToClient.cancel(true);
            }
        }

        private static String readLine(InputStream in) throws IOException {
            var sb = new StringBuilder();
            int c;
            while ((c = in.read()) != -1) {
                if (c == '\n') {
                    return sb.toString();
                }
                if (c != '\r') {
                    sb.append((char) c);
                }
            }
            return sb.isEmpty() ? null : sb.toString();
        }

        @Override
        public void close() {
            try {
                server.close();
            } catch (IOException ignored) {
                // shutting down
            }
            pool.shutdownNow();
        }
    }
}
