# Builds the demo application.
FROM maven:3.9-eclipse-temurin-21 AS build
# Node.js, which builds the user interface, needs this library.
RUN apt-get update && apt-get install -y --no-install-recommends libatomic1 && rm -rf /var/lib/apt/lists/*
WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre
RUN useradd --system batchharbor
USER batchharbor
COPY --from=build /src/batchharbor-demo/target/batchharbor-demo-*.jar /app.jar
ENTRYPOINT ["java", "-jar", "/app.jar"]
