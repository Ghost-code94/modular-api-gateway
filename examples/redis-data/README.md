# Redis Data Plugin Development Example

This example loads the separately developed `modular-api-redis-plugin` without
adding it to the gateway's Maven dependencies, container image, or release
artifacts. The gateway sees only a self-contained, checksum-pinned plugin JAR
and the generic `DataManagementOperations` SPI.

## Local installation

The checked-in configuration pins plugin commit
`2c9ce16990f25b3359b66e32c63008b740d5aa93` and JAR checksum
`52c5a3dd79b52eff90ab5ca27f5be7650f21f388349bcd3e7b0193295a4d2c6e`.
With both repositories next to each other, run:

```bash
./examples/redis-data/install-local-plugin.sh
```

Set `REDIS_PLUGIN_DIR` to use another checkout location. Set
`REDIS_PLUGIN_COMMIT` only when intentionally reviewing a newer plugin commit;
the script still requires the checked-in JAR checksum, so update the commit,
checksum, configuration, and documentation together after review.

The helper builds gateway `0.1.8` and its SPI, builds the plugin against that
explicit SPI JAR, verifies the resulting artifact, and atomically stages it
under the gitignored `examples/redis-data/plugins` directory. It never publishes an
artifact or uses package credentials. It refuses a dirty plugin checkout before
executing checkout-controlled build code.

Start Redis and the standalone gateway:

```bash
docker run --rm -d --name modular-api-redis-dev -p 6379:6379 redis:7.4-alpine

REDIS_URL=redis://127.0.0.1:6379 \
  java -jar gateway-app/target/modular-api-gateway.jar \
  --config=examples/redis-data/gateway.yaml
```

`GET /ready` verifies the configured plugin's Redis dependency. The standalone
gateway intentionally does not expose data-management operations as HTTP
endpoints. An embedded host calls
`runtime.dataManagementOperations("application-cache")` and uses only gateway
SPI request/result types.

## Public release acquisition

The runtime never clones a repository or executes a plugin build. Once a
reviewed immutable JAR exists at a public release, configure its exact filename,
digest, and HTTPS source. GitHub release assets redirect, so every possible
redirect hostname must be explicitly trusted for that artifact:

```yaml
plugins:
  directory: ./plugins
  artifacts:
    - id: modular-api-redis-plugin
      file: modular-api-redis-plugin-0.1.0-plugin.jar
      sha256: <reviewed-lowercase-sha256>
      sourceUrl: https://github.com/example/modular-api-redis-plugin/releases/download/v0.1.0/modular-api-redis-plugin-0.1.0-plugin.jar
      allowedRedirectHosts:
        - release-assets.githubusercontent.com
```

Redirects remain disabled when `allowedRedirectHosts` is empty. Every hop must
use HTTPS, cross-host redirects are limited to the explicit set and default TLS
port, and the installed bytes must still match `sha256`. GitHub Actions
artifacts are short-lived authenticated ZIP files and are not suitable runtime
plugin sources.

The Redis plugin is currently GPL-3.0-only. Keeping it separately installed
preserves the gateway's Apache-2.0 distribution boundary; review the combined
deployment's license obligations before redistribution.
