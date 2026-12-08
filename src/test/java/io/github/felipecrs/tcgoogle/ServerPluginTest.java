package io.github.felipecrs.tcgoogle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.StringReader;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.regex.Pattern;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.containers.Network;

/**
 * The server part of the plugin on real TeamCity servers: it loads in its own classloader, and a cloud
 * profile builds the connector, parses a service account key and runs a listing through the Google SDK.
 * The token URL of the key points at a closed local port, so nothing ever reaches Google.
 */
class ServerPluginTest {
    private static final Pattern CLASS_ERRORS = Pattern.compile(
            "NoClassDefFoundError|NoSuchMethodError|NoSuchFieldError|LinkageError|ClassNotFoundException|VerifyError|IncompatibleClassChangeError|ExceptionInInitializerError");

    static String[] versions() {
        return System.getProperty("teamcity.versions", "2024.12,2026.2.3").split(",");
    }

    @ParameterizedTest(name = "TeamCity {0}")
    @MethodSource("versions")
    void pluginLoadsAndProfileRunsTheListing(String version) throws Exception {
        try (Network network = Network.newNetwork();
             TeamCityServer server = new TeamCityServer(version, Plugin.serverZip(), network)) {
            server.start();
            server.init();

            JsonNode plugins = server.rest("GET", "/app/rest/server/plugins", null);
            boolean loaded = false;
            for (JsonNode p : plugins.path("plugin")) loaded |= "cloud-google".equals(p.path("name").asText());
            assertTrue(loaded, "cloud-google is not in the plugin list: " + plugins);

            server.rest("POST", "/app/rest/projects/_Root/projectFeatures", profile());

            String cloudsLog = org.awaitility.Awaitility.await().atMost(java.time.Duration.ofMinutes(2)).pollInterval(java.time.Duration.ofSeconds(3))
                    .until(() -> server.execInContainer("sh", "-c", "cat /opt/teamcity/logs/teamcity-clouds.log").getStdout(),
                            l -> l.contains("Failed to list instances in Google Cloud"));
            assertThat(cloudsLog).contains("Error getting access token for service account").contains("initialized");

            String logs = server.allLogs();
            assertFalse(CLASS_ERRORS.matcher(logs).find(), "Class loading errors in the server logs");
        }
    }

    static String profile() throws Exception {
        return profile(null);
    }

    static String profile(String images) throws Exception {
        java.security.KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(gen.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
        var key = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("type", "service_account").put("project_id", "harness").put("private_key_id", "1")
                .put("private_key", pem).put("client_email", "harness@harness.iam.gserviceaccount.com")
                .put("client_id", "1").put("token_uri", "http://127.0.0.1:1/token");
        var props = new com.fasterxml.jackson.databind.ObjectMapper().createArrayNode();
        String[][] kv = {{"name", "harness"}, {"cloud-code", "google"}, {"enabled", "true"}, {"profileId", "harness"},
                {"terminate-idle-time", "30"}, {"credentialsType", "key"}, {"secure:accessKey", key.toString()}};
        for (String[] e : kv) props.addObject().put("name", e[0]).put("value", e[1]);
        if (images != null) props.addObject().put("name", "source_images_json").put("value", images);
        var body = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("type", "CloudProfile");
        body.putObject("properties").set("property", props);
        return body.toString();
    }
}
