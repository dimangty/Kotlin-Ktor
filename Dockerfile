FROM gradle:8.14.3-jdk17-alpine AS builder

WORKDIR /workspace
COPY . .
RUN ./gradlew :backend:installDist --no-daemon

FROM eclipse-temurin:17-jre-alpine

WORKDIR /app
COPY --from=builder /workspace/backend/build/install/backend /app

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/health || exit 1

CMD ["/app/bin/backend"]
