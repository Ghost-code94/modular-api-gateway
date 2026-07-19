#!/bin/sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
GATEWAY_ROOT=$(CDPATH= cd -- "$SCRIPT_DIR/../.." && pwd)
PLUGIN_ROOT=${REDIS_PLUGIN_DIR:-"$GATEWAY_ROOT/../modular-api-redis-plugin"}
EXPECTED_COMMIT=${REDIS_PLUGIN_COMMIT:-"2c9ce16990f25b3359b66e32c63008b740d5aa93"}
PLUGIN_FILE=modular-api-redis-plugin-0.1.0-SNAPSHOT-plugin.jar
EXPECTED_SHA256=52c5a3dd79b52eff90ab5ca27f5be7650f21f388349bcd3e7b0193295a4d2c6e

sha256_file() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print $1}'
    else
        shasum -a 256 "$1" | awk '{print $1}'
    fi
}

if [ ! -d "$PLUGIN_ROOT/.git" ] || [ ! -x "$PLUGIN_ROOT/gradlew" ]; then
    printf '%s\n' "REDIS_PLUGIN_DIR must identify a modular-api-redis-plugin checkout" >&2
    exit 1
fi

ACTUAL_COMMIT=$(git -C "$PLUGIN_ROOT" rev-parse HEAD)
if [ "$ACTUAL_COMMIT" != "$EXPECTED_COMMIT" ]; then
    printf '%s\n' "plugin checkout must be pinned to $EXPECTED_COMMIT (found $ACTUAL_COMMIT)" >&2
    exit 1
fi
if [ -n "$(git -C "$PLUGIN_ROOT" status --porcelain --untracked-files=all)" ]; then
    printf '%s\n' "plugin checkout must be clean before executing its build" >&2
    exit 1
fi

"$GATEWAY_ROOT/mvnw" -q -f "$GATEWAY_ROOT/pom.xml" -pl gateway-app -am -DskipTests package
SPI_JAR="$GATEWAY_ROOT/gateway-spi/target/gateway-spi-0.1.8.jar"
"$PLUGIN_ROOT/gradlew" -p "$PLUGIN_ROOT" clean check assemble -PgatewaySpiJar="$SPI_JAR"

SOURCE_JAR="$PLUGIN_ROOT/build/libs/$PLUGIN_FILE"
if [ ! -f "$SOURCE_JAR" ] || [ -L "$SOURCE_JAR" ]; then
    printf '%s\n' "plugin build did not produce the expected regular JAR" >&2
    exit 1
fi

ACTUAL_SHA256=$(sha256_file "$SOURCE_JAR")
if [ "$ACTUAL_SHA256" != "$EXPECTED_SHA256" ]; then
    printf '%s\n' "plugin JAR checksum does not match the reviewed development pin" >&2
    exit 1
fi

DESTINATION_DIR="$SCRIPT_DIR/plugins"
if [ -L "$DESTINATION_DIR" ]; then
    printf '%s\n' "development plugin directory must not be a symlink" >&2
    exit 1
fi
mkdir -p "$DESTINATION_DIR"
DESTINATION="$DESTINATION_DIR/$PLUGIN_FILE"

if [ -e "$DESTINATION" ]; then
    if [ ! -f "$DESTINATION" ] || [ -L "$DESTINATION" ] ||
        [ "$(sha256_file "$DESTINATION")" != "$EXPECTED_SHA256" ]; then
        printf '%s\n' "existing staged plugin does not match the reviewed checksum" >&2
        exit 1
    fi
    printf '%s\n' "development plugin is already installed: $DESTINATION"
    exit 0
fi

TEMPORARY=$(mktemp "$DESTINATION_DIR/.redis-plugin.XXXXXX")
trap 'rm -f "$TEMPORARY"' EXIT HUP INT TERM
cp "$SOURCE_JAR" "$TEMPORARY"
if [ "$(sha256_file "$TEMPORARY")" != "$EXPECTED_SHA256" ]; then
    printf '%s\n' "staged plugin checksum changed during copy" >&2
    exit 1
fi
ln "$TEMPORARY" "$DESTINATION"
rm -f "$TEMPORARY"
trap - EXIT HUP INT TERM

printf '%s\n' "installed checksum-pinned development plugin: $DESTINATION"
