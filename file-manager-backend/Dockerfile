FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B clean package -DskipTests

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=builder /app/target/file-manager-backend-1.0.0.jar app.jar
EXPOSE 1001
ENTRYPOINT ["java", "-jar", "app.jar"]