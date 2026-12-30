FROM node:24-alpine AS web-build
WORKDIR /src
ARG NPM_REGISTRY=https://registry.npmjs.org
COPY package.json package-lock.json ./
RUN npm ci --registry="${NPM_REGISTRY}"
COPY apps ./apps
COPY packages ./packages
COPY tsconfig.json eslint.config.js ./
RUN npm run web:build

FROM eclipse-temurin:21-jdk-jammy AS backend-build
WORKDIR /src/services/backend
ARG MAVEN_MIRROR_URL=
COPY services/backend/pom.xml services/backend/mvnw ./
COPY services/backend/.mvn ./.mvn
RUN chmod +x mvnw \
  && if [ -n "${MAVEN_MIRROR_URL}" ]; then \
       mkdir -p /root/.m2 && printf '<settings><mirrors><mirror><id>custom</id><mirrorOf>*</mirrorOf><url>%s</url></mirror></mirrors></settings>\n' "${MAVEN_MIRROR_URL}" > /root/.m2/settings.xml; \
     fi \
  && ./mvnw -B -DincludeScope=runtime dependency:resolve
COPY services/backend/src ./src
COPY services/backend/checkstyle.xml ./checkstyle.xml
COPY --from=web-build /src/dist/web ./src/main/resources/static
RUN ./mvnw -B -DskipTests package

FROM eclipse-temurin:21-jre-jammy
ARG NODE_DIST_BASE=https://nodejs.org/dist
ENV LANG=C.UTF-8
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg curl ca-certificates xz-utils \
  && mkdir -p /app \
  && ffmpeg -version | head -n 1 | tee /app/ffmpeg-version.txt \
  && ARCH="$(dpkg --print-architecture)" \
  && case "${ARCH}" in \
       amd64) NODE_ARCH=x64; NODE_SHA256=60e3b0a8500819514aca603487c254298cd776de0698d3cd08f11dba5b8289a8 ;; \
       arm64) NODE_ARCH=arm64; NODE_SHA256=6b0863fb9f627bf4a6c5948dce1de4398174a2e05dbe717503d828e211ca01f0 ;; \
       *) echo "unsupported arch: ${ARCH}" >&2; exit 1 ;; \
     esac \
  && curl -fsSL "${NODE_DIST_BASE}/v24.11.1/node-v24.11.1-linux-${NODE_ARCH}.tar.xz" -o /tmp/node.tar.xz \
  && echo "${NODE_SHA256}  /tmp/node.tar.xz" | sha256sum -c - \
  && tar -xJf /tmp/node.tar.xz -C /usr/local --strip-components=1 \
  && rm -f /tmp/node.tar.xz \
  && node -v \
  && apt-get purge -y xz-utils && apt-get autoremove -y && rm -rf /var/lib/apt/lists/*
RUN groupadd --system pitaya && useradd --system --gid pitaya --home-dir /opt/pitaya --create-home pitaya
WORKDIR /opt/pitaya
COPY --from=backend-build /src/services/backend/target/backend-*.jar ./app.jar
COPY packages/contracts ./packages/contracts
COPY packages/dsh-tools ./packages/dsh-tools
COPY services/agent-runtime ./services/agent-runtime
COPY services/backend/src/main/java/dev/pitayaflow/backend/ReviewDraftContract.java \
     services/backend/src/main/java/dev/pitayaflow/backend/AnswerStatus.java \
     services/backend/src/main/java/dev/pitayaflow/backend/VideoQaDraft.java \
     ./services/backend/src/main/java/dev/pitayaflow/backend/
RUN chown -R pitaya:pitaya /opt/pitaya
USER pitaya
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError -Dsun.net.http.allowRestrictedHeaders=true"
EXPOSE 18080
HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 CMD curl -fsS http://127.0.0.1:18080/actuator/health || exit 1
ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS} -jar /opt/pitaya/app.jar"]
