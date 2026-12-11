FROM eclipse-temurin:17-jdk-alpine

WORKDIR /app

COPY *.java *.html *.css *.js *.csv ./

RUN javac AttendanceServer.java

EXPOSE 8080

CMD ["java", "AttendanceServer"]
