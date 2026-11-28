FROM eclipse-temurin:17.0.21.1_2-jdk AS build
WORKDIR /workspace/app

COPY gradlew build.gradle settings.gradle ./
COPY gradle gradle
COPY src src

RUN chmod +x ./gradlew

RUN ./gradlew build -x test

FROM eclipse-temurin:17.0.21.1_2-jre
ENV TZ=Asia/Seoul
COPY --from=build /workspace/app/build/libs/*.jar snac-server.jar
ENTRYPOINT ["java","-jar","/snac-server.jar"]
