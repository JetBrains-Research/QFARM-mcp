# syntax=docker/dockerfile:1

# ---- build ----------------------------------------------------------------
FROM gradle:8.14-jdk21 AS build
WORKDIR /src

# Dependency layer first: sources change far more often than the build files do.
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
RUN gradle --no-daemon dependencies --configuration runtimeClasspath > /dev/null 2>&1 || true

COPY db ./db
COPY src ./src
RUN gradle --no-daemon shadowJar

# ---- runtime --------------------------------------------------------------
# The JDK image, not -jre: the engine's GA library (Jenetics) asks RandomGeneratorFactory for
# "L64X256MixRandom", which lives in the `jdk.random` module. The Temurin JRE image is jlink'd without
# that module, so every search dies in a static initialiser with ExceptionInInitializerError.
FROM eclipse-temurin:21-jdk

# graphviz supplies `dot`, which the engine shells out to for full_tree.svg; without it the search
# still succeeds but the archive is missing that one file.
RUN apt-get update \
 && apt-get install -y --no-install-recommends graphviz \
 && rm -rf /var/lib/apt/lists/*

COPY --from=build /src/build/libs/qfarm-mcp-all.jar /opt/qfarm-mcp.jar

# The QFARM engine, pinned in .teamcity/engine.properties. It is not downloaded here: it must already be at
# engine/qfarm.jar in the build context -- put there by TeamCity's artifact dependency in CI, or by
# scripts/fetch-engine.sh locally -- and scripts/build-bundle.sh checks its sha256 before building.
# --chmod: the server runs as an unprivileged user, and a jar fetched via mktemp is 0600 on the host.
# The directory is created first because COPY --chmod would apply the same 0644 to the parent it
# creates, leaving it untraversable.
RUN mkdir -p /opt/qfarm
COPY --chmod=0644 engine/qfarm.jar /opt/qfarm/qfarm.jar

# Traceability: which server commit and which engine version are baked in (`docker inspect`, and the
# engine version is also reported by /v1/healthz). build-bundle.sh fills these in from git and
# .teamcity/engine.properties.
ARG QFARM_VERSION=unknown
ARG GIT_SHA=unknown
LABEL qfarm.engine.version="${QFARM_VERSION}" \
      org.opencontainers.image.revision="${GIT_SHA}"

ENV QFARM_ENGINE_VERSION=${QFARM_VERSION} \
    STORAGE_DIR=/data \
    QFARM_JAR_PATH=/opt/qfarm/qfarm.jar \
    BIND_HOST=0.0.0.0 \
    PORT=8080

RUN useradd --system --uid 10001 --create-home qfarm && mkdir -p /data && chown qfarm:qfarm /data
USER qfarm

VOLUME /data
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
  CMD ["/opt/java/openjdk/bin/java", "-XX:+UseSerialGC", "-cp", "/opt/qfarm-mcp.jar", "org.jetbrains.bio.qfarm.mcp.HealthCheckKt"]

ENTRYPOINT ["java","-jar","/opt/qfarm-mcp.jar"]
