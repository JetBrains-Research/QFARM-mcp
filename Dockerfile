# Runtime image for qfarm-mcp: the server's shadow jar and the pinned QFARM engine jar on a JDK.
# Nothing is compiled here; the jars are built beforehand. One file serves both places it is built:
#
#   - this checkout, via docker-compose.yml, which passes the jars' repository paths: run
#     scripts/fetch-engine.sh once (engine/qfarm.jar) and ./gradlew shadowJar after every change
#     (build/libs/qfarm-mcp-all.jar);
#   - the dist package from scripts/build-bundle.sh, which ships this file unchanged with the jars
#     next to it under the default names below; `docker compose up -d --build` builds it there.
#
# COPY keeps the jars' permission bits, and both arrive as 0644 (fetch-engine.sh and build-bundle.sh
# set that explicitly, Gradle writes it), so the unprivileged server can read them.

# The JDK image, not -jre: the engine's GA library (Jenetics) asks RandomGeneratorFactory for
# "L64X256MixRandom", which lives in the `jdk.random` module. The Temurin JRE image is jlink'd without
# that module, so every search dies in a static initialiser with ExceptionInInitializerError.
FROM eclipse-temurin:21-jdk

# graphviz supplies `dot`, which the engine shells out to for full_tree.svg; without it the search
# still succeeds but the archive is missing that one file. sqlite3 is the shell for the metadata file
# (`docker compose exec qfarm-mcp sqlite3 /data/metadata.db`); the server itself does not need it.
RUN apt-get update \
 && apt-get install -y --no-install-recommends graphviz sqlite3 \
 && rm -rf /var/lib/apt/lists/*

# Where the two jars are in the build context. The defaults are the dist package's layout.
ARG SERVER_JAR=qfarm-mcp.jar
# The QFARM engine, pinned in engine.properties. It is never downloaded here.
ARG ENGINE_JAR=qfarm.jar
RUN mkdir -p /opt/qfarm
COPY ${SERVER_JAR} /opt/qfarm-mcp.jar
COPY ${ENGINE_JAR} /opt/qfarm/qfarm.jar

# Traceability: which server commit is baked in (`docker inspect`). Filled in for the dist package;
# `unknown` in development. The engine version needs no label: the server jar carries
# engine.properties and reports it on /v1/healthz.
ARG GIT_SHA=unknown
LABEL org.opencontainers.image.revision="${GIT_SHA}"

ENV STORAGE_DIR=/data \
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
