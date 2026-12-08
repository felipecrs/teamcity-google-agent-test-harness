package io.github.felipecrs.tcgoogle;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.Map;
import jetbrains.buildServer.clouds.CloudInstanceUserData;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.MountableFile;

/**
 * The agent part of the plugin (gson and httpclient) on a real TeamCity agent: it reads the instance metadata
 * from a stub of the Google metadata server, and must register with the name and configuration the metadata carries.
 */
class AgentPluginTest {
    private static final String AGENT_NAME = "gce-agent-1";
    private static final String VERSION = System.getProperty("teamcity.agent.version", "2024.12");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void agentRegistersWithTheNameFromTheGoogleMetadata() throws Exception {
        String userData = new CloudInstanceUserData(AGENT_NAME, "", "http://" + TeamCityServer.ALIAS + ":8111", 600L, "harness", "harness",
                Map.of("harness.custom.parameter", "from-metadata")).serialize();
        String metadata = JSON.createObjectNode().put("name", AGENT_NAME)
                .<com.fasterxml.jackson.databind.node.ObjectNode>set("attributes", JSON.createObjectNode().put("teamcityData", userData))
                .<com.fasterxml.jackson.databind.node.ObjectNode>set("networkInterfaces", JSON.readTree(
                        "[{\"accessConfigs\":[{\"externalIp\":\"203.0.113.7\"}]}]")).toString();

        HttpServer stub = HttpServer.create(new InetSocketAddress(0), 0);
        stub.createContext("/computeMetadata/v1/instance/", ex -> {
            byte[] body = metadata.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Metadata-Flavor", "Google");
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        stub.start();
        Testcontainers.exposeHostPorts(stub.getAddress().getPort());

        Path agentPart = Plugin.unpackedAgentPart();
        try (Network network = Network.newNetwork();
             TeamCityServer server = new TeamCityServer(VERSION, Plugin.serverZip(), network);
             GenericContainer<?> agent = new GenericContainer<>("jetbrains/teamcity-agent:" + VERSION)) {
            server.start();
            server.init();

            agent.withNetwork(network).withNetworkAliases("tc-agent")
                    .withCreateContainerCmdModifier(cmd -> cmd.withUser("0"))
                    .withEnv("SERVER_URL", "http://" + TeamCityServer.ALIAS + ":8111")
                    .withEnv("GCE_METADATA_HOST", "host.testcontainers.internal:" + stub.getAddress().getPort())
                    .withCopyFileToContainer(MountableFile.forHostPath(agentPart), "/opt/buildagent/plugins/cloud-google")
                    .waitingFor(Wait.forLogMessage(".*Google Compute integration is available.*", 1).withStartupTimeout(Duration.ofMinutes(5)));
            agent.start();

            JsonNode registered = Awaitility.await().atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(3)).until(() -> {
                JsonNode agents = server.rest("GET", "/app/rest/agents?locator=authorized:any,connected:any&fields=agent(id,name)", null);
                for (JsonNode a : agents.path("agent")) if (AGENT_NAME.equals(a.path("name").asText())) return a;
                return null;
            }, a -> a != null);

            server.putText("/app/rest/agents/id:" + registered.path("id").asText() + "/authorized", "true");
            String id = registered.path("id").asText();
            String propsText;
            try {
                propsText = Awaitility.await().atMost(Duration.ofMinutes(2)).pollInterval(Duration.ofSeconds(3)).until(() -> {
                    StringBuilder props = new StringBuilder();
                    server.rest("GET", "/app/rest/agents/id:" + id + "?fields=properties(property(name,value))", null)
                            .path("properties").path("property")
                            .forEach(p -> props.append(p.path("name").asText()).append('=').append(p.path("value").asText()).append('\n'));
                    return props.toString();
                }, t -> t.contains("harness.custom.parameter"));
            } catch (RuntimeException e) {
                System.err.println("AGENT DEBUG: " + server.rest("GET", "/app/rest/agents/id:" + id, null) + "\n" + agent.getLogs().lines().filter(l -> l.contains("oogle") || l.contains("config param")).collect(java.util.stream.Collectors.joining("\n")));
                throw e;
            }
            assertThat(propsText)
                    .contains("harness.custom.parameter=from-metadata")
                    .contains("google.instance.name=" + AGENT_NAME);
            assertThat(agent.getLogs()).doesNotContain("NoClassDefFoundError", "NoSuchMethodError", "ClassNotFoundException", "LinkageError");
        } finally {
            stub.stop(0);
            try (var files = Files.walk(agentPart)) {
                files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            }
        }
    }
}
