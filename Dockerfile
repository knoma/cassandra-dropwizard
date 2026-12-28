# Stage 1: build the fat jar with the Gradle wrapper. The tests need Cassandra, so they run in CI, not here.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
# Only what the jar is built from, so editing docs, compose files or tests doesn't rerun Gradle.
# The cache mount keeps the Gradle distribution and dependencies between builds.
COPY gradlew settings.gradle build.gradle.kts gradle.properties ./
COPY gradle gradle
COPY src/main src/main
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --quiet shadowJar

# Stage 2: the runtime image, a JRE and the jar.
FROM eclipse-temurin:25-jre
# curl for the HEALTHCHECK; the base image has neither curl nor wget.
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /opt/app
COPY --from=build /src/build/libs/cassandra-dropwizard-all.jar app.jar
COPY config.yml .

# AOT cache (JDK 25, JEPs 483/514/515): a training run records which classes the app loads and links, and the
# JVM writes them to app.aot; every later start maps that file instead of redoing the work. There is no Cassandra
# here, so the run stops at the first connection attempt (exit 1 is expected) and the cache covers startup up to
# that point: about 1.2s -> 0.7s. shutdownWaitPeriod=0s skips the 5s shutdown delay after that failure.
# The cache only applies when the runtime JVM matches the training run, so the flags that matter are in ENTRYPOINT
# below, not in JDK_JAVA_OPTIONS.
RUN CASSANDRA_HOST=127.0.0.1 CASSANDRA_PORT=1 \
    java -XX:+UseCompactObjectHeaders -Xmx256m -XX:AOTCacheOutput=app.aot -Ddw.health.shutdownWaitPeriod=0s \
        -jar app.jar server config.yml \
    > /dev/null 2>&1; test -s app.aot

# Any user but root; the app only reads its files and writes to stdout.
USER 10001

EXPOSE 9000 9001
# Heap follows the container's memory limit. 50%, not the usual 75%: about 240 MB of this app's memory is outside
# the heap (AOT cache, code cache, metaspace, thread stacks, Netty buffers). Measured with compose's 768m limit: a
# 371 MB heap and 605 MB at peak under bulk imports; 75% of 512m got the container OOM-killed. Override
# JDK_JAVA_OPTIONS for other JVM flags.
ENV JDK_JAVA_OPTIONS="-XX:MaxRAMPercentage=50"
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=3 \
    CMD curl -fsS http://localhost:9001/healthcheck > /dev/null || exit 1
# -XX:+UseCompactObjectHeaders (JEP 519): 8-byte object headers; must match the training run for the AOT cache.
ENTRYPOINT ["java", "-XX:+UseCompactObjectHeaders", "-XX:AOTCache=app.aot", "-jar", "app.jar", "server", "config.yml"]
