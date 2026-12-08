package io.github.felipecrs.tcgoogle;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.CookieManager;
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
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TOKEN = "harness-token";
    private static final Pattern CSRF = Pattern.compile("tc-csrf-token\" content=\"([^\"]*)");
    private final HttpClient http = HttpClient.newHttpClient();
    // The maintenance pages tie their CSRF token to a session cookie, which REST calls must not carry
    private final HttpClient maintenanceHttp = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    
    TeamCityServer(String version, Path pluginZip, Network network) {
        super("jetbrains/teamcity-server:" + version);
        withNetwork(network).withNetworkAliases(ALIAS);
        withCopyFileToContainer(MountableFile.forHostPath(pluginZip), "/data/teamcity_server/datadir/plugins/cloud-google.zip");
        withExposedPorts(8111);
        waitingFor(Wait.forHttp("/").forStatusCodeMatching(c -> true).withStartupTimeout(Duration.ofMinutes(5)));
        withServerOpts("");
    }

    /** Adds JVM options to the server, such as internal properties. */
    TeamCityServer withServerOpts(String extra) {
        // A known super user token: newer versions do not print one in the log
        withEnv("TEAMCITY_SERVER_OPTS", "-Dteamcity.startup.maintenance=false -Dteamcity.superUser.token=" + TOKEN + " " + extra);
        return this;
    }

    /**
     * Gets the server past its first start screens, which the UI would otherwise ask for: confirming the new
     * installation and accepting the license agreement (a page of its own before 2025, a maintenance stage after).
     */
    void init() throws Exception {
        org.awaitility.Awaitility.await().atMost(Duration.ofMinutes(5)).pollInterval(Duration.ofSeconds(3)).until(() -> {
            try {
                if (send("GET", "/app/rest/server", null, null).statusCode() == 200) return true;
                String page = maintenanceHttp.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/mnt/")).header("Authorization", basic()).build(), HttpResponse.BodyHandlers.ofString()).body();
                Matcher csrf = CSRF.matcher(page);
                if (page.contains("Stage: FIRST_START_SCREEN") && csrf.find()) {
                    mnt(csrf.group(1), "goNewInstallation", "dataDirPath=/data/teamcity_server/datadir&restore=false");
                } else if (page.contains("Stage: LICENSE_AGREEMENT_SCREEN") && csrf.find()) {
                    mnt(csrf.group(1), "acceptLicenseAgreement", "");
                } else if (send("GET", "/showAgreement.html", null, null).statusCode() == 200) {
                    send("POST", "/showAgreement.html", "accept=on&Continue=Continue", "application/x-www-form-urlencoded");
                }
            } catch (Exception e) {
                // not up yet
            }
            return false;
        });
    }

    private static String basic() {
        return "Basic " + java.util.Base64.getEncoder().encodeToString((":" + TOKEN).getBytes());
    }

    private void mnt(String csrf, String command, String body) throws Exception {
        maintenanceHttp.send(HttpRequest.newBuilder(URI.create(baseUrl() + "/mnt/do/" + command))
                .header("Authorization", basic())
                .header("X-TC-CSRF-Token", csrf).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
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
                .header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString((":" + TOKEN).getBytes()))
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
