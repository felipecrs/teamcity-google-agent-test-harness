# teamcity-google-agent-test-harness

End-to-end checks for the [TeamCity Google Cloud Agents plugin](https://github.com/JetBrains/teamcity-google-agent), run against real TeamCity containers with [Testcontainers](https://java.testcontainers.org/). Unit tests cannot show that a plugin loads in TeamCity's classloader or that its agent part works on a real agent. These can.

| Test | What it proves |
| --- | --- |
| `ServerPluginTest` | The server zip loads in its own classloader, and a cloud profile builds the connector, parses a service account key and runs an instance listing through the Google SDK. The key's token URL points at a closed local port, so nothing reaches Google. No `NoClassDefFoundError`, `NoSuchMethodError` or similar anywhere in the server logs. |
| `AgentPluginTest` | A real TeamCity agent with the agent part of the plugin reads instance metadata from a stub of the Google metadata server (gson and httpclient), registers with the name in that metadata, and gets the configuration parameters it carries. |
| `FlociTest` | Against the [floci-gcp](https://floci.io/floci-gcp/) emulator instead of Google, a cloud profile starts a VM from an image (with the TeamCity metadata set) and terminates it. A second test sends an image with a network and no subnet through a recording proxy and checks the instance request carries that network. |

## Run it

Build the plugin first, then point the harness at the server zip (the agent part is taken from inside it):

```bash
cd ../teamcity-google-agent && ./gradlew build   # needs JDK 11 to 15 with Gradle 6.6, any JDK 11+ with Gradle 7.6
cd ../teamcity-google-agent-test-harness
./gradlew test -Pplugin.zip=../teamcity-google-agent/google-cloud-server/build/distributions/cloud-google.zip
```

Needs Docker and JDK 11 or newer. With Colima, set `DOCKER_HOST=unix://$HOME/.colima/default/docker.sock` and `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock`. Images used: `jetbrains/teamcity-server` and `jetbrains/teamcity-agent` (a few GB each on first pull).

`-Pteamcity.versions=2024.12` picks the TeamCity versions for `ServerPluginTest` (default `2024.12,2026.2.3`: the oldest the plugin supports and a current one).

## License

The harness accepts the [TeamCity license agreement](https://www.jetbrains.com/legal/docs/teamcity/license/) on each throwaway server it starts, because the server refuses to work until someone does. By running it you accept that agreement.

## Known limits

- Stop, reset and the settings-page lookups (zones, machine types, networks) are not covered yet, and nothing here talks to real Google Cloud.
