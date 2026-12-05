# Build the application with the Gradle wrapper and JDK 25 (required by the Restate SDK 2.11).
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY gradlew ./
COPY gradle/ gradle/
COPY settings.gradle.kts build.gradle.kts gradle.properties ./
RUN ./gradlew --version > /dev/null
COPY src/ src/
RUN ./gradlew installDist --no-daemon

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /src/build/install/cashi-backend-challenge/ ./
EXPOSE 8081 9080
ENTRYPOINT ["/app/bin/cashi-backend-challenge"]
