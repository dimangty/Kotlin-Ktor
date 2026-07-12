# docker/backend/Dockerfile — сборочный образ backend API
# Использует installDist, JDK 21
# См. docs/api-deviations.md, раздел Infrastructure

FROM gradle:8.14.3-jdk21 AS builder

WORKDIR /workspace

RUN printf 'rootProject.name = "ShopKMP-backend"\ninclude(":backend")\n' > settings.gradle.kts

COPY build.gradle.kts .
COPY gradle.properties .
COPY gradle/ gradle/
COPY gradlew gradlew.bat ./
COPY backend/ backend/

RUN ./gradlew :backend:installDist --no-daemon

FROM eclipse-temurin:21-jdk-alpine

RUN apk add --no-cache fontconfig ttf-dejavu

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
