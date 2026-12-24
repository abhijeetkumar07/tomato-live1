# One image: the Spring Boot backend, with the frontend bundled in as static files.
# Build context is the repository root (Railway and docker compose both use it).

# --- build ---
FROM maven:3.9-eclipse-temurin-21 AS build
ENV MAVEN_OPTS="-Djava.net.preferIPv4Stack=true -Daether.connector.http.retryHandler.count=5"
WORKDIR /src/backend
COPY backend/pom.xml .
COPY backend/src ./src
COPY frontend /src/frontend
RUN mvn -B -ntp -Djava.net.preferIPv4Stack=true -Daether.connector.requestTimeout=60000 -Daether.connector.connectTimeout=15000 -Daether.connector.http.retryHandler.count=5 -Dmaven.artifact.threads=8 package -DskipTests

# --- run ---
FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --system --uid 10001 app
COPY --from=build /src/backend/target/tomato-live.jar /app/app.jar
USER app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+UseG1GC"
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
