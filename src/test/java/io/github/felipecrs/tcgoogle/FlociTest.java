package io.github.felipecrs.tcgoogle;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * The server part of the plugin against floci-gcp, a GCP emulator: a cloud profile starts a VM from an image,
 * then terminates it, and the plugin does it all through the Compute Engine REST API of the emulator.
 */
class FlociTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String FLOCI_IMAGE = "floci/floci-gcp:0.14.0";
    private static final String PROJECT = "harness";
    private static final String ZONE = "us-central1-a";
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void profileStartsAndTerminatesAnInstance() throws Exception {
        try (Network network = Network.newNetwork();
             GenericContainer<?> floci = new GenericContainer<>(FLOCI_IMAGE)
                     .withNetwork(network).withNetworkAliases("floci-gcp").withExposedPorts(4588)
                     .waitingFor(Wait.forHttp("/").forStatusCodeMatching(c -> c < 500).withStartupTimeout(Duration.ofMinutes(2)));
             TeamCityServer server = new TeamCityServer("2024.12", Plugin.serverZip(), network)
                     .withServerOpts("-Dteamcity.google.api.endpoint=http://floci-gcp:4588")) {
            floci.start();
            String compute = "http://" + floci.getHost() + ":" + floci.getMappedPort(4588) + "/compute/v1/projects/" + PROJECT;
            seed(compute);

            server.start();
            server.init();
            server.rest("POST", "/app/rest/projects/_Root/projectFeatures", ServerPluginTest.profile(image()));

            String id = "profileId:google-1,id:img1";
            // TeamCity starts the first instance itself, to learn the agent details of the image
            try {
                Awaitility.await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofSeconds(3)).until(() -> instances(compute), l -> l.size() == 1);
            } catch (Exception e) {
                System.out.println(server.execInContainer("sh", "-c", "cat /opt/teamcity/logs/teamcity-clouds.log; tail -50 /opt/teamcity/logs/teamcity-server.log").getStdout());
                System.out.println(floci.getLogs());
                throw e;
            }
            JsonNode vm = Awaitility.await().atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(3))
                    .until(() -> instances(compute), l -> l.size() == 1).get(0);
            assertThat(vm.path("status").asText()).isIn("PROVISIONING", "STAGING", "RUNNING");
            assertThat(vm.path("metadata").toString()).contains("teamcityData", "teamcityProfile");

            String instanceId = server.rest("GET", "/app/rest/cloud/instances?locator=image:(id:(" + id + "))", null)
                    .path("cloudInstance").get(0).path("id").asText();
            server.rest("DELETE", "/app/rest/cloud/instances/id:(" + instanceId + ")", null);

            Awaitility.await().atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(3))
                    .until(() -> instances(compute), l -> l.isEmpty() || "TERMINATED".equals(l.get(0).path("status").asText()));
        }
    }

    /**
     * An image that names a network and no subnet must create the instance on that network. floci insists on a
     * subnet, so the instance itself is refused: the test looks at the request the plugin sends instead.
     */
    @Test
    void instanceRequestCarriesTheNetworkOfTheImage() throws Exception {
        BlockingQueue<String> inserts = new LinkedBlockingQueue<>();
        HttpServer proxy = HttpServer.create(new InetSocketAddress(0), 0);
        try (Network network = Network.newNetwork();
             GenericContainer<?> floci = new GenericContainer<>(FLOCI_IMAGE)
                     .withExposedPorts(4588)
                     .waitingFor(Wait.forHttp("/").forStatusCodeMatching(c -> c < 500).withStartupTimeout(Duration.ofMinutes(2)))) {
            floci.start();
            String flociUrl = "http://" + floci.getHost() + ":" + floci.getMappedPort(4588);
            seed(flociUrl + "/compute/v1/projects/" + PROJECT);

            // Forwards everything to floci and keeps the body of every instance insert
            proxy.createContext("/", ex -> {
                byte[] body = ex.getRequestBody().readAllBytes();
                String path = ex.getRequestURI().toString();
                if ("POST".equals(ex.getRequestMethod()) && path.contains("/instances")) inserts.add(new String(body));
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(flociUrl + path))
                        .method(ex.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
                String type = ex.getRequestHeaders().getFirst("Content-Type");
                if (type != null) b.header("Content-Type", type);
                HttpResponse<byte[]> r;
                try {
                    r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                ex.getResponseHeaders().add("Content-Type", "application/json");
                ex.sendResponseHeaders(r.statusCode(), r.body().length == 0 ? -1 : r.body().length);
                if (r.body().length > 0) ex.getResponseBody().write(r.body());
                ex.close();
            });
            proxy.start();
            int port = proxy.getAddress().getPort();
            Testcontainers.exposeHostPorts(port);

            try (TeamCityServer server = new TeamCityServer("2024.12", Plugin.serverZip(), network)
                    .withServerOpts("-Dteamcity.google.api.endpoint=http://host.testcontainers.internal:" + port)) {
                server.start();
                server.init();
                server.rest("POST", "/app/rest/projects/_Root/projectFeatures", ServerPluginTest.profile(image(false)));

                String insert = inserts.poll(2, TimeUnit.MINUTES);
                assertThat(insert).as("instance insert request").isNotNull();
                JsonNode nic = JSON.readTree(insert).path("networkInterfaces").get(0);
                assertThat(nic.path("network").asText()).endsWith("global/networks/net1");
                assertThat(nic.path("name").asText()).doesNotContain("net1");
            }
        } finally {
            proxy.stop(0);
        }
    }

    private static String image() {
        return image(true);
    }

    private static String image(boolean withSubnet) {
        return "[{\"source-id\":\"img1\",\"imageType\":\"Image\",\"sourceImage\":\"img1\",\"zone\":\"" + ZONE
                + "\",\"network\":\"net1\"," + (withSubnet ? "\"subnet\":\"sub1\"," : "") + "\"machineType\":\"e2-small\",\"maxInstances\":1,\"profileId\":\"google-1\"}]";
    }

    /** floci answers every write with an operation that completes later, so each resource waits for its dependency. */
    private void seed(String compute) throws Exception {
        post(compute + "/global/networks", "{\"name\":\"net1\",\"autoCreateSubnetworks\":false}");
        await(compute + "/global/networks/net1");
        post(compute + "/regions/us-central1/subnetworks",
                "{\"name\":\"sub1\",\"network\":\"projects/" + PROJECT + "/global/networks/net1\",\"ipCidrRange\":\"10.0.0.0/24\"}");
        post(compute + "/zones/" + ZONE + "/disks", "{\"name\":\"d1\",\"sizeGb\":\"10\"}");
        await(compute + "/zones/" + ZONE + "/disks/d1");
        Awaitility.await().atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(2)).until(() ->
                post(compute + "/global/images", "{\"name\":\"img1\",\"sourceDisk\":\"projects/" + PROJECT + "/zones/" + ZONE + "/disks/d1\"}") < 300);
        await(compute + "/global/images/img1");
    }

    private JsonNode instances(String compute) throws Exception {
        JsonNode all = JSON.readTree(get(compute + "/aggregated/instances").body()).path("items");
        var list = JSON.createArrayNode();
        all.forEach(zone -> zone.path("instances").forEach(list::add));
        return list;
    }

    private void await(String url) {
        Awaitility.await().atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1)).until(() -> get(url).statusCode() == 200);
    }

    private HttpResponse<String> get(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private int post(String url, String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .header("Accept", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }
}
