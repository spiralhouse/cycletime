# Multi-stage build optimized for artifact caching (SPI-474)
# This Dockerfile is designed to work with pre-built JAR artifacts from CI
# Stage 1: Runtime image with JRE
FROM eclipse-temurin:21-jre-alpine

# Accept version as build argument for labeling and metadata
ARG VERSION=unknown

# Install required libraries
RUN apk add --no-cache \
    ca-certificates

# Create non-root user
RUN addgroup -g 1000 cycletime && \
    adduser -D -u 1000 -G cycletime cycletime

WORKDIR /app

# Copy the pre-built JAR file from CI build artifacts (SPI-474)
# This JAR is downloaded as an artifact from the previous build stage
COPY --chown=cycletime:cycletime build/libs/cycletime-server.jar /app/cycletime-server.jar

# Everything that must outlive the container: database, access token and backups
RUN mkdir -p /app/data && chown -R cycletime:cycletime /app/data && chmod 700 /app/data

# Switch to non-root user
USER cycletime

# Labels for metadata and versioning
LABEL org.opencontainers.image.title="CycleTime Server"
LABEL org.opencontainers.image.description="CycleTime project orchestration framework MCP server"
LABEL org.opencontainers.image.version="$VERSION"
LABEL org.opencontainers.image.vendor="Spiral House"
LABEL org.opencontainers.image.source="https://github.com/spiralhouse/cycletime"

# Run with the port published to this machine only, and keep the data in a named volume:
#   docker run -p 127.0.0.1:47821:47821 -v cycletime-data:/app/data ghcr.io/spiralhouse/cycletime
#   docker exec <container> cat /app/data/token
# HOST is set because a published port cannot reach the container's own loopback address.
# Every path but /health still needs the token.
ENV CYCLETIME_HOME=/app/data
ENV CYCLETIME_PORT=47821
ENV HOST=0.0.0.0
ENV CYCLETIME_VERSION="$VERSION"

VOLUME ["/app/data"]

EXPOSE 47821

HEALTHCHECK --interval=30s --timeout=3s --start-period=10s --retries=3 \
    CMD wget --no-verbose --tries=1 --spider http://127.0.0.1:47821/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/cycletime-server.jar"]
