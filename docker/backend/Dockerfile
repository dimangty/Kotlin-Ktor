# docker/backend/Dockerfile — сборочный образ backend API
# Использует installDist, JDK 21
# См. docs/api-deviations.md, раздел Infrastructure

FROM gradle:8.14.3-jdk21 AS builder

WORKDIR /workspace

RUN printf 'rootProject.name = "ShopKMP-backend"\n\
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")\n\
\n\
pluginManagement {\n\
    repositories {\n\
        google {\n\
            mavenContent {\n\
                includeGroupAndSubgroups("androidx")\n\
                includeGroupAndSubgroups("com.android")\n\
                includeGroupAndSubgroups("com.google")\n\
            }\n\
        }\n\
        mavenCentral()\n\
        gradlePluginPortal()\n\
    }\n\
}\n\
\n\
dependencyResolutionManagement {\n\
    repositories {\n\
        google {\n\
            mavenContent {\n\
                includeGroupAndSubgroups("androidx")\n\
                includeGroupAndSubgroups("com.android")\n\
                includeGroupAndSubgroups("com.google")\n\
            }\n\
        }\n\
        mavenCentral()\n\
    }\n\
}\n\
\n\
include(":backend")\n' > settings.gradle.kts

COPY build.gradle.kts .
COPY gradle.properties .
COPY gradle/ gradle/
COPY gradlew gradlew.bat ./
COPY backend/ backend/

RUN gradle :backend:installDist --no-daemon

FROM eclipse-temurin:21-jre-alpine

RUN apk add --no-cache fontconfig ttf-dejavu bash

RUN adduser -D -u 10001 app && \
    mkdir -p /var/log/shopkmp /var/uploads/shopkmp /opt/app && \
    chown -R app:app /var/log/shopkmp /var/uploads/shopkmp /opt/app

WORKDIR /app
COPY --from=builder /workspace/backend/build/install/backend /app
RUN chown -R app:app /app

COPY docker/backend/entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh

USER app

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/health/ready || exit 1

ENTRYPOINT ["/entrypoint.sh"]
