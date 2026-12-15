# syntax=docker/dockerfile:1

# Packages the shaded JAR that the build verified, nothing is compiled here: run
# ./mvnw verify (CI) or ./mvnw package (locally) first. The image then holds
# exactly that JAR, built and tested in one environment, see
# doc/design/oci-image.md. The build context admits only the JAR
# (.dockerignore); with more than one JAR in target/ the COPY fails, run
# ./mvnw clean package.
#
# The base is glibc-based Ubuntu, which is required by the netty-tcnative
# native libraries bundled in the shaded JAR (they ship for glibc Linux, macOS
# and Windows, not musl), see doc/design/oci-image.md.
#
# Pinned by digest, so the same JAR always gives the same image; Dependabot
# proposes the newest 25-jre digest weekly, and a change here is a new version.
FROM eclipse-temurin:25-jre@sha256:9d77fb5aea608a432ba5d27f56955e785b8f7f2f646672f702d1c662d4de556c
WORKDIR /app

# Non-root, matching the Helm chart's runAsUser/runAsGroup. The numeric IDs need
# no /etc/passwd entry and work with readOnlyRootFilesystem.
USER 65532:65532

# A fixed mode: the image layer records it, so the permissions of the
# downloaded file would otherwise change the digest. Owned by root, read-only.
COPY --chmod=0444 target/sensepitch-edge-*-with-dependencies.jar /app/sensepitch-edge.jar

# Exec form, no shell: java is PID 1 and receives SIGTERM directly, so the
# graceful shutdown in README.md runs. CMD is the mounted config.yml, matching
# the Helm chart and overridable per container (docker run image <config>).
ENTRYPOINT ["java", "-jar", "/app/sensepitch-edge.jar"]
CMD ["/etc/sensepitch/config/config.yml"]

# https, metrics, admin (see charts/sensepitch-edge/values.yaml).
EXPOSE 17443 9400 9401
