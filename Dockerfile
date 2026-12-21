# Stage 1: Build Spring Boot fat JAR
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
RUN mvn -q -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -q -DskipTests package

# Stage 2: Minimal runtime image
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/tomato-live-1.0.0.jar app.jar
RUN mkdir -p /app/data
EXPOSE 8000
ENV PORT=8000 \
    ENABLE_EVAL_HOOKS=true \
    PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70.0", "-XX:+UseG1GC", "-jar", "/app/app.jar"]
