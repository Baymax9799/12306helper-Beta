# 构建层：产出 jar；WITH_BROWSER=true 时额外下载 Chromium
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src

ARG WITH_BROWSER=false
# 可选：国内网络下 Maven 中央仓库很慢，传 --build-arg MAVEN_MIRROR=<镜像地址> 加速
ARG MAVEN_MIRROR=
RUN if [ -n "$MAVEN_MIRROR" ]; then \
      mkdir -p /root/.m2 && \
      printf '%s' '<settings><mirrors><mirror><id>mirror</id><mirrorOf>central</mirrorOf><url>'"$MAVEN_MIRROR"'</url></mirror></mirrors></settings>' \
        > /root/.m2/settings.xml; \
    fi

COPY pom.xml .
RUN mvn -B -q -DskipTests dependency:go-offline || true

COPY src ./src
RUN if [ "$WITH_BROWSER" = "true" ]; then \
      mvn -B -q -DskipTests -Pwith-browser package; \
    else \
      mvn -B -q -DskipTests package; \
    fi

# 只有带浏览器的版本才下载 Chromium（headless shell，比完整包小）
ENV PLAYWRIGHT_BROWSERS_PATH=/ms-playwright
RUN mkdir -p /ms-playwright \
 && if [ "$WITH_BROWSER" = "true" ]; then \
      mvn -q org.codehaus.mojo:exec-maven-plugin:3.1.0:java \
        -Dexec.mainClass=com.microsoft.playwright.CLI \
        -Dexec.args="install --only-shell chromium"; \
    fi

# 运行层
FROM eclipse-temurin:17-jre-jammy

ARG WITH_BROWSER=false

# 时区与中文 locale
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl tzdata locales \
 && sed -i 's/^# *\(zh_CN.UTF-8\)/\1/' /etc/locale.gen \
 && sed -i 's/^# *\(en_US.UTF-8\)/\1/' /etc/locale.gen \
 && locale-gen \
 && update-locale LANG=zh_CN.UTF-8 \
 && ln -snf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
 && echo "Asia/Shanghai" > /etc/timezone

# 浏览器版本才装 Chromium 的运行库；精简版不装，镜像能小 300MB
RUN if [ "$WITH_BROWSER" = "true" ]; then \
      apt-get install -y --no-install-recommends \
        libnss3 libnspr4 libatk1.0-0 libatk-bridge2.0-0 libcups2 libdrm2 \
        libxkbcommon0 libxcomposite1 libxdamage1 libxfixes3 libxrandr2 \
        libgbm1 libpango-1.0-0 libcairo2 libasound2 libxshmfence1 libx11-xcb1 \
        fonts-liberation; \
    fi; \
    rm -rf /var/lib/apt/lists/*

ENV LANG=zh_CN.UTF-8 \
    LANGUAGE=zh_CN:zh \
    LC_ALL=zh_CN.UTF-8 \
    PLAYWRIGHT_BROWSERS_PATH=/ms-playwright

RUN useradd --uid 1000 --create-home --home-dir /home/app app \
 && mkdir -p /data /ms-playwright \
 && chown -R 1000:1000 /data /ms-playwright /home/app

WORKDIR /app
COPY --from=build /src/target/12306helper.jar /app/app.jar
COPY --from=build --chown=1000:1000 /ms-playwright /ms-playwright

# 声明数据卷；不写业务 ENV，避免创建容器时被预填。
VOLUME ["/data"]

USER 1000
EXPOSE 28080

HEALTHCHECK --interval=30s --timeout=5s --start-period=25s --retries=3 \
  CMD curl -fsS "http://127.0.0.1:${PORT:-28080}/healthz" || exit 1

ENTRYPOINT ["sh", "-c", "exec java ${JAVA_OPTS:--Xms256m -Xmx768m} -jar /app/app.jar"]
