# Redis Data Plugin Development Example

This example loads the separately developed `modular-api-redis-plugin` without
adding it to the gateway's Maven dependencies, container image, or release
artifacts. The gateway sees only a self-contained, checksum-pinned plugin JAR
and the generic `DataManagementOperations` SPI.

## Local installation

The checked-in configuration pins plugin commit
`75ad10e9db97283d639bb5d6afecbcdecd5095d0` and JAR checksum
`089135764f77eb307ff26637c7a8bc68d70ae2bf2e31ce3e091cb958d4665763`.
With both repositories next to each other, run:

```bash
./examples/redis-data/install-local-plugin.sh
```

Set `REDIS_PLUGIN_DIR` to use another checkout location. Set
`REDIS_PLUGIN_COMMIT` only when intentionally reviewing a newer plugin commit;
the script still requires the checked-in JAR checksum, so update the commit,
checksum, configuration, and documentation together after review.

The helper builds gateway `0.1.10` and its SPI, builds plugin version `0.1.0`
against that explicit SPI JAR, verifies the resulting artifact, and atomically
stages it under the gitignored `examples/redis-data/plugins` directory. It never
publishes an artifact or uses package credentials. It refuses a dirty plugin
checkout before executing checkout-controlled build code.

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

## Private GitHub Packages acquisition

The reviewed plugin is published manually as this private Maven package:

```text
io.github.ghostcode94.gateway.plugins:modular-api-redis-plugin:0.1.0:plugin@jar
```

The runtime never resolves that coordinate, clones a repository, or executes a
plugin build. It downloads the immutable JAR at the coordinate's exact Maven
URL and verifies the pinned digest before installation:

```yaml
plugins:
  directory: ./plugins
  artifacts:
    - id: modular-api-redis-plugin
      file: modular-api-redis-plugin-0.1.0-plugin.jar
      sha256: 089135764f77eb307ff26637c7a8bc68d70ae2bf2e31ce3e091cb958d4665763
      sourceUrl: https://maven.pkg.github.com/Ghost-code94/modular-api-redis-plugin/io/github/ghostcode94/gateway/plugins/modular-api-redis-plugin/0.1.0/modular-api-redis-plugin-0.1.0-plugin.jar
      allowedRedirectHosts:
        - github-registry-files.githubusercontent.com
      basicAuth:
        username: Ghost-code94
        passwordRef: env://GH_TOKEN
```

`GH_TOKEN` must have `read:packages` access to the private package. A repository
Actions secret named `GH_TOKEN` exists only inside that repository's workflow;
it is not automatically available to a standalone gateway, an embedded API
process, Fly, ECS, or a local JVM. Inject it into the process environment using
the runtime's secret manager. Never place the token in `sourceUrl`, checked-in
configuration, command output, or logs.

GitHub Maven authenticates the initial `maven.pkg.github.com` request and then
redirects the JAR download to `github-registry-files.githubusercontent.com`.
That exact destination is allowlisted, but the gateway strips `Authorization`
from the redirected request instead of sending the package token to the asset
host. When the checksum-verified JAR is already present, the gateway does not
make a network request or resolve `passwordRef`; the cached artifact therefore
needs no token. GitHub Actions artifacts remain unsuitable runtime sources
because they are short-lived authenticated ZIP files.

The Redis plugin is currently GPL-3.0-only. Keeping it separately installed
preserves the gateway's Apache-2.0 distribution boundary; review the combined
deployment's license obligations before redistribution.
