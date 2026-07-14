# Gateway Embedded Ktor 1.6 Runtime

This module packages the gateway policy engine as a Ktor 1.6 library. It is for
applications that want the modular gateway as a JAR instead of a separate
reverse-proxy process.

Use `EmbeddedGatewayRuntime.fromConfigFile(...)` to load strict YAML and pinned
plugins, then call `installEmbeddedGateway(runtime)` during Ktor application
setup. See [the embedded runtime docs](../docs/embedded-ktor16.md) for behavior
and integration notes.
