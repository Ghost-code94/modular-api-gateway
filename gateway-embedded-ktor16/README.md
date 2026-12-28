# Gateway Embedded Ktor Runtime

This module packages the gateway policy engine as a Ktor 3.5 library. It is for
applications that want the modular gateway as a JAR instead of a separate
reverse-proxy process.

The `gateway-embedded-ktor16` artifact and package names are retained for
source/binary compatibility with existing host applications.

Use `EmbeddedGatewayRuntime.fromConfigFile(...)` to load strict YAML and pinned
plugins, then call `installEmbeddedGateway(runtime)` during Ktor application
setup. See [the embedded runtime docs](../docs/embedded-ktor16.md) for behavior
and integration notes.
