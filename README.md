# teamcity-google-agent-test-harness

End-to-end checks for the [TeamCity Google Cloud Agents plugin](https://github.com/JetBrains/teamcity-google-agent), run against real TeamCity containers with [Testcontainers](https://java.testcontainers.org/). Unit tests cannot show that a plugin loads in TeamCity's classloader or that its agent part works on a real agent. These can.

| Test | What it proves |
| --- | --- |
| `ServerPluginTest` | The server zip loads in its own classloader, and a cloud profile builds the connector, parses a service account key and runs an instance listing through the Google SDK. The key's token URL points at a closed local port, so nothing reaches Google. No `NoClassDefFoundError`, `NoSuchMethodError` or similar anywhere in the server logs. |
| `AgentPluginTest` | A real TeamCity agent with the agent part of the plugin reads instance metadata from a stub of the Google metadata server (gson and httpclient), registers with the name in that metadata, and gets the configuration parameters it carries. |

## Run it

Build the plugin first, then point the harness at the server zip (the agent part is taken from inside it):

```bash
cd ../teamcity-google-agent && ./gradlew build   # needs JDK 11 to 15 with Gradle 6.6, any JDK 11+ with Gradle 7.6
cd ../teamcity-google-agent-test-harness
./gradlew test -Pplugin.zip=../teamcity-google-agent/google-cloud-server/build/distributions/cloud-google.zip
```

Needs Docker and JDK 11 or newer. With Colima, set `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`. Images used: `jetbrains/teamcity-server` and `jetbrains/teamcity-agent` (a few GB each on first pull).

`-Pteamcity.versions=2024.12` picks the TeamCity versions for `ServerPluginTest` (default `2024.12`, the oldest the plugin supports).

## License

The harness accepts the [TeamCity license agreement](https://www.jetbrains.com/legal/docs/teamcity/license/) on each throwaway server it starts, because the server refuses to work until someone does. By running it you accept that agreement.

## Known limits

- TeamCity 2026.2.3 is not automated yet: it no longer prints the super user token, and its license screen sits in the maintenance wizard. The plugin itself loads and runs a profile there (checked by hand).
- VM start, stop and delete are not covered: the plugin only lets two of its Google clients take a custom endpoint, so an emulator such as [floci-gcp](https://floci.io/floci-gcp/) cannot stand in for Google yet.
