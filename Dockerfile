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

# ---- engine ---------------------------------------------------------------
# The QFARM engine jar, pulled from a pinned TeamCity build rather than vendored into the repo.
# Bump QFARM_BUILD_ID, QFARM_ARTIFACT and QFARM_SHA256 together -- the artifact is published under its
# version, so the file name moves with the build id; the checksum is what actually pins it, since
# TeamCity artifacts can be re-uploaded or cleaned out from under us.
# The `builds/id:N` locator is immutable; `lastSuccessful` and tags re-resolve, which defeats the point.
FROM curlimages/curl:8.11.1 AS engine
ARG TC_URL=https://teamcity.jetbrains.com
ARG QFARM_BUILD_ID=6457381
ARG QFARM_ARTIFACT=qfarm-0.1.17.jar
ARG QFARM_SHA256=762f63ab9f016eb990a35fce2c804a16764a4ed591621d5eb64fa1bdd8fe6490
WORKDIR /tmp
# BuildKit mounts secrets root-owned and 0400, but this image's default user is `curl_user`, which
# then cannot read the token. The stage is discarded after the COPY, so root here costs nothing.
USER root
# The token arrives as a BuildKit secret, never an ARG: ARG values are readable in `docker history`.
RUN --mount=type=secret,id=tc_token \
    curl -fsSL --retry 3 --retry-all-errors \
      -H "Authorization: Bearer $(cat /run/secrets/tc_token)" \
      -o qfarm.jar \
      "${TC_URL}/app/rest/builds/id:${QFARM_BUILD_ID}/artifacts/content/${QFARM_ARTIFACT}" \
 && echo "${QFARM_SHA256}  qfarm.jar" | sha256sum -c -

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
COPY --from=engine /tmp/qfarm.jar /opt/qfarm/qfarm.jar

# Re-declared: ARGs do not cross stage boundaries. Records which engine build is baked in, so a
# running container can be traced back to a TeamCity build with `docker inspect`.
ARG QFARM_BUILD_ID
LABEL qfarm.engine.build-id="${QFARM_BUILD_ID}"

ENV STORAGE_DIR=/data \
    QFARM_JAR_PATH=/opt/qfarm/qfarm.jar \
    BIND_HOST=0.0.0.0 \
    PORT=8080

RUN useradd --system --uid 10001 --create-home qfarm && mkdir -p /data && chown qfarm:qfarm /data
USER qfarm

VOLUME /data
EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
  CMD ["/opt/java/openjdk/bin/java", "-XX:+UseSerialGC", "-cp", "/opt/qfarm-mcp.jar", "qfarm.mcp.HealthCheckKt"]

ENTRYPOINT ["java","-jar","/opt/qfarm-mcp.jar"]
