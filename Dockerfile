FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /app

COPY pom.xml .
COPY src ./src

RUN mvn -B -DskipTests package

COPY scripts/deployment/RenderNeonProbe.java /tmp/RenderNeonProbe.java
RUN mvn -B org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy -Dartifact=org.postgresql:postgresql:42.7.15 -DoutputDirectory=/opt/neon-probe \
    && javac -d /opt/neon-probe /tmp/RenderNeonProbe.java

FROM eclipse-temurin:17-jre

WORKDIR /app

COPY --from=build /app/target/*.jar app.jar
COPY --from=build /opt/neon-probe /opt/neon-probe

EXPOSE 8080

ENTRYPOINT ["/bin/sh", "-c", "java -cp /opt/neon-probe:/opt/neon-probe/postgresql-42.7.15.jar RenderNeonProbe || true; unset NEON_PROBE_HOST NEON_PROBE_DATABASE NEON_PROBE_USERNAME NEON_PROBE_PASSWORD; exec java -jar /app/app.jar"]
