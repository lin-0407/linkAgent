# 复用后端相同的构建步骤和展开布局，记忆评测也需要 DJL 从普通依赖 jar 加载词表。
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY backend/pom.xml .
RUN mvn -B -DskipTests dependency:go-offline
COPY backend/src ./src
RUN mvn -DskipTests package \
    && java -Djarmode=tools -jar target/linkAgent-0.0.1-SNAPSHOT.jar extract --destination target/extracted

# 隔离评测已禁用媒体和采集，不安装无关的 FFmpeg/Python，避免首次启动被系统软件源阻塞。
FROM eclipse-temurin:21-jre-noble
WORKDIR /app
COPY --from=build /workspace/target/extracted/lib/ /app/lib/
COPY --from=build /workspace/target/extracted/linkAgent-0.0.1-SNAPSHOT.jar /app/app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-Xms128m", "-Xmx512m", "-XX:+UseSerialGC", "-jar", "/app/app.jar"]
