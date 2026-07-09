FROM gradle:8.14.3-jdk21 AS builder

WORKDIR /workspace

# Минимальный settings.gradle.kts только для backend: Gradle не конфигурирует
# composeApp (Android Gradle Plugin) и iOS-модули, которым нужен Android SDK.
# Это решает "SDK location not found" при сборке в контейнере без Android SDK.
RUN printf 'rootProject.name = "ShopKMP-backend"\ninclude(":backend")\n' > settings.gradle.kts

# Сначала копируем файлы сборки для кэширования слоёв
COPY build.gradle.kts .
COPY gradle/ gradle/
COPY gradlew gradlew.bat ./
COPY backend/ backend/

RUN ./gradlew :backend:installDist --no-daemon

FROM eclipse-temurin:21-jre-alpine

RUN apk add --no-cache fontconfig ttf-dejavu

RUN adduser -D -u 10001 app && \
    mkdir -p /var/log/shopkmp /var/uploads/shopkmp && \
    chown -R app:app /var/log/shopkmp /var/uploads/shopkmp

WORKDIR /app
COPY --from=builder /workspace/backend/build/install/backend /app
RUN chown -R app:app /app

USER app

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/health || exit 1

CMD ["/app/bin/backend"]
