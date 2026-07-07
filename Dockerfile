FROM gradle:8.14.3-jdk17 AS builder

WORKDIR /workspace

# Минимальный settings.gradle.kts только для backend: Gradle не конфигурирует
# composeApp (Android Gradle Plugin) и iOS-модули, которым нужен Android SDK.
# Это решает "SDK location not found" при сборке в контейнере без Android SDK.
COPY settings.gradle.kts backend-settings.gradle.kts
RUN printf 'rootProject.name = "ShopKMP-backend"\ninclude(":backend")\n' > settings.gradle.kts

# Сначала копируем файлы сборки для кэширования слоёв
COPY build.gradle.kts .
COPY gradle/ gradle/
COPY gradlew gradlew.bat ./
COPY backend/ backend/

RUN ./gradlew :backend:installDist --no-daemon

FROM eclipse-temurin:17-jre-alpine

WORKDIR /app
COPY --from=builder /workspace/backend/build/install/backend /app

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=3s --start-period=5s --retries=3 \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/health || exit 1

CMD ["/app/bin/backend"]
