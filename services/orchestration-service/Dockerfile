# syntax=docker/dockerfile:1.6
# Build from the repository root:  docker build -f services/orchestration-service/Dockerfile -t booking-platform/orchestration-service:$(git rev-parse --short HEAD) .
# (scripts/docker-build.sh builds and tags every service.)

# --- Build: Maven compiles the service and the common module it depends on
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY . .
# The cache mount keeps downloaded dependencies between builds. Tests, formatting and static
# analysis are the pipeline's job (mvn verify), not the image's.
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -ntp -q -pl services/orchestration-service -am package \
      -DskipTests -Dspotless.check.skip=true -Dspotbugs.skip=true -Djacoco.skip=true \
 && cp services/orchestration-service/target/orchestration-service-*-SNAPSHOT.jar /workspace/app.jar

# --- Run: distroless, no shell, non-root
FROM gcr.io/distroless/java17-debian12:nonroot
ARG GIT_SHA=unknown
LABEL org.opencontainers.image.title="orchestration-service" \
      org.opencontainers.image.revision="${GIT_SHA}" \
      org.opencontainers.image.source="https://github.com/md-nayeem-khan/high-throughput-booking-and-payment-orchestration-system"
WORKDIR /app
COPY --from=build --chown=nonroot:nonroot /workspace/app.jar /app/app.jar

# JVM (docs/performance.md):
#  - G1 with a 100 ms pause goal, chosen explicitly: below 1792 MB or with one CPU the JVM picks the
#    serial collector, whose pauses stop the whole service
#  - heap sized by the container's memory limit (75 %), half of it from the start, so it does not
#    grow by full collections under the first load
#  - a JVM that runs out of memory exits, so it is restarted
# The chart adds JDK_JAVA_OPTIONS (jvmOptions in values.yaml), such as the CPUs the JVM sizes for.
ENV JAVA_TOOL_OPTIONS="-XX:+UseG1GC -XX:MaxGCPauseMillis=100 -XX:InitialRAMPercentage=50 -XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Djava.security.egd=file:/dev/urandom"
ENV GIT_SHA=${GIT_SHA}
EXPOSE 8004
HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=5 \
  CMD ["java", "-cp", "/app/app.jar", "-Dloader.main=com.booking.orchestration.common.health.HealthProbe", "org.springframework.boot.loader.launch.PropertiesLauncher", "8004"]
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
