# --- build ---------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
COPY examples ./examples
RUN mvn -B -q package -DskipTests

# --- run -----------------------------------------------------------------
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/tradecore.jar /app/tradecore.jar
COPY --from=build /src/examples /app/examples
VOLUME /app/data
EXPOSE 9000 8080
# Default: the exchange server with the web dashboard on 8080. Override the command to run the CLI or bots.
ENTRYPOINT ["java", "-Xms1g", "-Xmx1g", "-cp", "/app/tradecore.jar"]
CMD ["com.tradecore.server.EngineServer", "--port=9000", "--journal=/app/data/journal.bin"]
