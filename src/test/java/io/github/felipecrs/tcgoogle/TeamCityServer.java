package io.github.felipecrs.tcgoogle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/** A throwaway TeamCity server with the plugin installed, driven through its REST API as the super user. */
final class TeamCityServer extends GenericContainer<TeamCityServer> {
    static final String ALIAS = "tc-server";
    private static final Pattern TOKEN = Pattern.compile("Super user authentication token: (\\d+)");
    private static final ObjectMapper JSON = new ObjectMapper();
    private final HttpClient http = HttpClient.newHttpClient();
    private String token;

    TeamCityServer(String version, Path pluginZip, Network network) {
        super("jetbrains/teamcity-server:" + version);
        withNetwork(network).withNetworkAliases(ALIAS);
        withCreateContainerCmdModifier(cmd -> cmd.withUser("0"));
        withEnv("TEAMCITY_SERVER_OPTS", "-Dteamcity.startup.maintenance=false");
        withCopyFileToContainer(MountableFile.forHostPath(pluginZip), "/data/teamcity_server/datadir/plugins/cloud-google.zip");
        withExposedPorts(8111);
        waitingFor(Wait.forLogMessage(".*Super user authentication token.*", 1).withStartupTimeout(Duration.ofMinutes(5)));
    }

    /** Adds JVM options to the server, such as internal properties. */
    TeamCityServer withServerOpts(String opts) {
        withEnv("TEAMCITY_SERVER_OPTS", "-Dteamcity.startup.maintenance=false " + opts);
        return this;
    }

    /** Waits for the server and accepts the license agreement, which the UI would otherwise ask for. */
    void init() throws Exception {
        Matcher m = TOKEN.matcher(getLogs());
        if (!m.find()) throw new IllegalStateException("No super user token in the server log");
        token = m.group(1);
        org.awaitility.Awaitility.await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2)).until(() -> {
            try { return send("GET", "/showAgreement.html", null, null).statusCode() == 200; } catch (Exception e) { return false; }
        });
        send("POST", "/showAgreement.html", "accept=on&Continue=Continue", "application/x-www-form-urlencoded");
        org.awaitility.Awaitility.await().atMost(Duration.ofMinutes(2)).until(() -> rest("GET", "/app/rest/server", null).has("version"));
    }

    String baseUrl() { return "http://" + getHost() + ":" + getMappedPort(8111); }

    JsonNode rest(String method, String path, String body) throws Exception {
        HttpResponse<String> r = send(method, path, body, "application/json");
        if (r.statusCode() >= 400) throw new IllegalStateException(method + " " + path + " -> " + r.statusCode() + " " + r.body());
        return r.body().isBlank() ? JSON.createObjectNode() : JSON.readTree(r.body());
    }

    void putText(String path, String body) throws Exception {
        HttpResponse<String> r = send("PUT", path, body, "text/plain", "text/plain");
        if (r.statusCode() >= 400) throw new IllegalStateException("PUT " + path + " -> " + r.statusCode() + " " + r.body());
    }

    private HttpResponse<String> send(String method, String path, String body, String contentType) throws Exception {
        return send(method, path, body, contentType, "application/json");
    }

    private HttpResponse<String> send(String method, String path, String body, String contentType, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString((":" + token).getBytes()))
                .header("Accept", accept);
        if (contentType != null) b.header("Content-Type", contentType);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** All server-side logs, where class loading failures end up. */
    String allLogs() throws Exception {
        return execInContainer("sh", "-c", "cat /opt/teamcity/logs/*.log").getStdout();
    }
}
