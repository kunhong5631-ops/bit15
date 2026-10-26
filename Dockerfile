# ─── Build stage ────────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jdk-jammy AS build

WORKDIR /app

# Copy the wrapper and build files first so dependency downloads are cached
# across builds as long as these haven't changed - saves rebuild time when
# only source changes.
COPY gradlew .
COPY gradle ./gradle
COPY build.gradle* settings.gradle* ./

# Make the wrapper script executable (git on Windows/some checkouts can lose the +x bit)
RUN chmod +x ./gradlew

# Pre-fetch dependencies (fails quietly if this Gradle version doesn't support the flag,
# but still warms the cache via the build step below either way)
RUN ./gradlew --no-daemon dependencies || true

# Now copy the rest of the source and build
COPY src ./src
RUN ./gradlew --no-daemon clean bootJar -x test

# ─── Run stage ──────────────────────────────────────────────────────────────
FROM eclipse-temurin:21-jre-jammy AS run

WORKDIR /app

# Log timestamps (console and logs/*.log) in Eastern time instead of UTC.
# Override per container with `TZ: <zone>` under environment in docker-compose.yml.
ENV TZ=America/New_York

# Run as a non-root user - good practice for anything handling API keys/private keys
RUN useradd -r -u 1001 -m botuser
# Log file + trades CSV + stats go here; docker-compose mounts ./logs over it
RUN mkdir -p /app/logs && chown botuser /app/logs
USER botuser

# Copy the built jar from the build stage.
# `bootJar` (Spring Boot's Gradle plugin task) outputs to build/libs/ -
# adjust the glob if your project name/version differs, or run
# `./gradlew bootJar` locally once and check `build/libs/` to confirm the name.
COPY --from=build /app/build/libs/*.jar app.jar

# If your private key files are mounted at runtime rather than baked into the
# image (recommended - don't bake secrets into the image), expect them at this
# path and mount it via docker-compose volumes, e.g.:
#   volumes:
#     - ./keys:/app/keys:ro
# and point KAL_PRIVATE_KEY_PATH / KAL_DEMO_PRIVATE_KEY_PATH1 at /app/keys/... accordingly.

ENTRYPOINT ["java", "-jar", "app.jar"]