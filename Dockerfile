# --- build ---
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
ENV MAVEN_OPTS="-Djava.net.preferIPv4Stack=true -Daether.connector.http.retryHandler.count=5"
COPY pom.xml .
RUN mvn -q -B -Dmaven.artifact.threads=2 dependency:go-offline
COPY src ./src
RUN mvn -B -Djava.net.preferIPv4Stack=true -Daether.connector.requestTimeout=60000 -Daether.connector.connectTimeout=15000 -Dmaven.artifact.threads=2 package -DskipTests

# --- run ---
FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --system --uid 10001 app
COPY --from=build /src/target/tomato-live.jar /app/app.jar
USER app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+UseG1GC"
EXPOSE 8080
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
