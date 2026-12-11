FROM maven:3.9-eclipse-temurin-21 AS java-build
WORKDIR /build
COPY pom.xml ./
COPY backend ./backend
COPY mock-providers ./mock-providers
RUN mvn -B --no-transfer-progress -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre AS runtime
WORKDIR /app
RUN mkdir -p logs state target && chown -R 10001:10001 /app
USER 10001:10001
ENTRYPOINT ["java", "-Duser.timezone=UTC", "-jar", "/app/application.jar"]

FROM runtime AS api
COPY --from=java-build /build/backend/target/*.jar /app/application.jar
EXPOSE 8080

FROM runtime AS simulator
COPY --from=java-build /build/mock-providers/target/*.jar /app/application.jar

FROM flyway/flyway:11 AS migrate
COPY backend/src/main/resources/db/migration/ /flyway/sql/

FROM node:24-bookworm-slim AS web-build
WORKDIR /build/client
COPY .prettier* /build/
COPY client/package*.json ./
RUN npm ci
COPY client ./
COPY backend/src/main/resources/graphql /build/backend/src/main/resources/graphql
RUN npm run build

FROM nginx:stable-alpine AS web-local
COPY docker/nginx-local.conf /etc/nginx/conf.d/default.conf
COPY --from=web-build /build/client/dist/client/browser/ /usr/share/nginx/html/

FROM nginx:stable-alpine AS web
COPY ops/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=web-build /build/client/dist/client/browser/ /usr/share/nginx/html/
