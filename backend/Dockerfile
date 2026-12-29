FROM maven:3.9-eclipse-temurin-25-alpine AS build
WORKDIR /src

COPY pom.xml .
COPY shared/pom.xml shared/pom.xml
COPY backend/pom.xml backend/pom.xml
COPY bot/pom.xml bot/pom.xml
RUN mvn -q -B -pl shared,backend -am dependency:go-offline

COPY shared/src shared/src
COPY backend/src backend/src
RUN mvn -q -B -pl backend -am package -DskipTests

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app

RUN addgroup -S app && adduser -S app -G app
COPY --from=build /src/backend/target/backend.jar /app/backend.jar

USER app
ENV JAVA_OPTS="--enable-native-access=ALL-UNNAMED -XX:+UseZGC -XX:+UseCompactObjectHeaders -Xms512m -Xmx5g"
EXPOSE 8000

CMD ["sh", "-c", "exec java $JAVA_OPTS -jar /app/backend.jar"]
