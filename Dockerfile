# Multi-stage build for Render / Docker deployment (zero local Maven install needed)
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY docker/maven-settings.xml /app/maven-settings.xml
COPY pom.xml .
COPY src ./src
# Build directly via Google Maven Central mirror with gentle concurrency to avoid HTTP 429 on shared build IPs
RUN mvn -B -s /app/maven-settings.xml \
    -Dmaven.artifact.threads=2 \
    -Dmaven.wagon.http.retryHandler.count=5 \
    package -DskipTests

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S tomato && adduser -S tomato -G tomato
COPY --from=build /app/target/tomato-live-1.0.0.jar app.jar
USER tomato
EXPOSE 8080
# Tuned to stay safely inside Render 512MB RAM free/starter container
ENV JAVA_OPTS="-Xmx320m -Xms128m -XX:+UseSerialGC -Djava.security.egd=file:/dev/./urandom"
ENTRYPOINT ["sh", "-c", "java $JAVA_OPTS -jar /app/app.jar"]
