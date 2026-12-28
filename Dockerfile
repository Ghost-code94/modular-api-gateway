# syntax=docker/dockerfile:1.7

FROM maven:3.9.16-eclipse-temurin-21-alpine AS build
WORKDIR /workspace
COPY . .
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -DskipTests package

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -g 10001 -S gateway \
    && adduser -u 10001 -S -D -H -G gateway gateway
WORKDIR /app
RUN mkdir -p /app/plugins && chown 10001:10001 /app/plugins
COPY --from=build --chown=10001:10001 \
    /workspace/gateway-app/target/modular-api-gateway.jar \
    /app/gateway.jar
COPY --from=build --chown=10001:10001 \
    /workspace/LICENSE \
    /workspace/NOTICE \
    /workspace/gateway-app/target/generated-sources/license/THIRD-PARTY.txt \
    /app/
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/gateway.jar"]
