## Multi-stage build for Fly.io (Java 8)
## - build stage compiles src/*.java into /app/bin
## - runtime stage runs the server, serving static files from /app/web

FROM eclipse-temurin:8-jdk AS build
WORKDIR /app
COPY src ./src
RUN mkdir -p bin && javac -d bin src/*.java

FROM eclipse-temurin:8-jre
WORKDIR /app
ENV PORT=8080
ENV WEB_ROOT=web
COPY --from=build /app/bin ./bin
COPY web ./web
EXPOSE 8080
CMD ["java", "-cp", "bin", "App"]


