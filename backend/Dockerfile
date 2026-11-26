FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY backend/pom.xml ./pom.xml
RUN mvn -q dependency:copy-dependencies -DincludeArtifactIds=sqlite-jdbc,slf4j-api -DoutputDirectory=/app/libs
COPY backend/NgoServer.java ./NgoServer.java
RUN mkdir out && javac -encoding UTF-8 -d out NgoServer.java

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/out ./out
COPY --from=build /app/libs ./libs
COPY *.html ./
COPY css ./css
COPY js ./js
ENV PORT=8080
ENV DATA_DIR=/var/data
EXPOSE 8080
CMD ["sh", "-c", "java -cp 'out:libs/*' backend.NgoServer"]
