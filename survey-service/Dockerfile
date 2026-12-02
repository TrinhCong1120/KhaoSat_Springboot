FROM maven:3.9-eclipse-temurin-17 AS build

ENV MAVEN_OPTS="-Djava.net.preferIPv6Addresses=true -Djava.net.preferIPv4Stack=false"

WORKDIR /workspace
COPY pom.xml .
RUN mvn -B -DskipTests dependency:go-offline

# invalidate cache for rebuild
ARG CACHE_BUST=2026-11-25-v3-phase7c
COPY src src
RUN mvn -B -DskipTests -o package || mvn -B -DskipTests package

FROM eclipse-temurin:17-jre

ENV JAVA_OPTS="-Djava.net.preferIPv6Addresses=true -Djava.net.preferIPv4Stack=false"

WORKDIR /app
COPY --from=build /workspace/target/*.jar app.jar

EXPOSE 8080
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
