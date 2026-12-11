FROM node:24.22.3-bookworm-slim@sha256:873f586f3794f52281bd039bf02c048a0be08fde619338f9941bad1eb6b34530 AS frontend

WORKDIR /workspace/frontend
COPY frontend/package.json frontend/package-lock.json frontend/.npmrc ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY frontend/ ./
RUN npm run build


FROM eclipse-temurin:21.0.13.1_2-jdk-jammy@sha256:d8f38a1b0dd10ea48bfdd161614157d29ef6154ca86371446dcd54cadcda8faf AS backend

RUN apt-get update \
    && apt-get install --yes --no-install-recommends ca-certificates curl unzip \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /workspace/backend
COPY backend/ ./
COPY --from=frontend /workspace/frontend/dist ./src/main/resources/static
RUN --mount=type=cache,id=maven,target=/root/.m2,sharing=locked \
    chmod +x mvnw \
    && attempt=1 \
    && while true; do \
         if ./mvnw --batch-mode --no-transfer-progress -DskipTests package; then \
           break; \
         fi; \
         if [ "$attempt" -ge 3 ]; then \
           exit 1; \
         fi; \
         attempt=$((attempt + 1)); \
         sleep 5; \
       done


FROM eclipse-temurin:21.0.13.1_2-jre-jammy@sha256:a1f290685211bdddc1bae17d9de360807e6e2c21db84111d9420416786905e9c

RUN groupadd --gid 10001 app \
    && useradd --uid 10001 --gid app --home-dir /nonexistent --no-create-home --shell /usr/sbin/nologin app

WORKDIR /app
COPY --from=backend --chown=app:app /workspace/backend/target/ragent-next-backend-0.0.1-SNAPSHOT.jar ./app.jar

ENV JAVA_TOOL_OPTIONS="-Djava.io.tmpdir=/tmp"
USER app
EXPOSE 8080

HEALTHCHECK --interval=5s --timeout=2s --start-period=20s --retries=12 \
  CMD ["bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080"]

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
