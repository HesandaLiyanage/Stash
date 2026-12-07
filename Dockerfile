# Stash node image. Only Docker is needed to build it: no local Java or Maven.

# ---- Stage 1: build stash.jar ----
FROM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /src
# Copy the pom alone first: dependencies are downloaded in their own layer,
# so editing Java code does not re-download them on the next build.
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
# Tests run locally with `mvn package`; skip them here to keep image builds fast.
RUN mvn -B -q package -DskipTests

# ---- Stage 2: small runtime image with only a JRE and the jar ----
FROM eclipse-temurin:25-jre
# Run as an unprivileged user, not root.
RUN useradd --system --uid 10001 stash && mkdir -p /data && chown stash /data
COPY --from=build /src/target/stash.jar /app/stash.jar
USER stash
EXPOSE 9000
ENTRYPOINT ["java", "-jar", "/app/stash.jar", "/config/node.yaml"]
