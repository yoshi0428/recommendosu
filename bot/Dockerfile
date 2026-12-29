FROM maven:3.9-eclipse-temurin-25-alpine AS build
WORKDIR /src

COPY pom.xml .
COPY shared/pom.xml shared/pom.xml
COPY backend/pom.xml backend/pom.xml
COPY bot/pom.xml bot/pom.xml
RUN mvn -q -B -pl shared,bot -am dependency:go-offline

COPY shared/src shared/src
COPY bot/src bot/src
RUN mvn -q -B -pl bot -am package -DskipTests

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app

RUN addgroup -S app && adduser -S app -G app
COPY --from=build /src/bot/target/lib /app/lib
COPY --from=build /src/bot/target/bot-*.jar /app/bot.jar

USER app
ENV JAVA_OPTS="-XX:+UseSerialGC -XX:+UseCompactObjectHeaders -Xms64m -Xmx256m"
CMD ["sh", "-c", "exec java $JAVA_OPTS -jar /app/bot.jar"]
