FROM maven:3.9-eclipse-temurin-21 AS build
ARG COORDINATOR_URL=https://bend.theswagostack.in
WORKDIR /src
COPY pom.xml .
COPY src ./src
RUN mvn -B package -DskipTests -Dshaded.name=swago-gpu-agent "-Dcoordinator.url=${COORDINATOR_URL}"

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S swago && adduser -S -G swago -h /home/swago swago
WORKDIR /app
COPY --from=build --chown=swago:swago /src/target/swago-gpu-agent.jar /app/swago-gpu-agent.jar
USER swago
ENTRYPOINT ["java", "-jar", "/app/swago-gpu-agent.jar"]
CMD ["start"]
