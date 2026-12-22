# agent AI 交易员：LLM Graph 并行 + 策略实盘(quant 库)。三进程最吃内存
# JDK 非 JRE：保留 jstack/jmap 诊断工具
# 这个是 Ubuntu 版，另外两个服务是 alpine 版：agy 官方不支持 alpine
# 版本钉死，升 JDK 三个 Dockerfile 一起改这一行
FROM eclipse-temurin:25.0.5_8-jdk

WORKDIR /app
# 部署脚本在容器里用 wget 问就绪、传交接单，用的是 busybox 的 wget（请求体能从标准输入读），Ubuntu 版不带
RUN mkdir -p /dumps \
    && apt-get update \
    && apt-get install -y --no-install-recommends busybox \
    && rm -rf /var/lib/apt/lists/* \
    && ln -s "$(command -v busybox)" /usr/local/bin/wget

# agy（谷歌 Antigravity 的官方命令行）默认不装。要让管理员的 trader 用 agy & MCP 跑的才装：
# 打镜像时加 --build-arg INSTALL_AGY=true（线上是在 .env 里写 WIIB_AGY_INSTALL=true，部署脚本会带上）。
# 装的是官方安装脚本给的原版，不改它。脚本是 bash 写的；curl 运行时也要用（agy 每次调模型前靠它打回本进程）。
# 脚本只会装当时的最新版。AGY_VERSION 是部署脚本问来的官方最新版本号，只用来决定这一层重不重装：
# 和上一次一样就用缓存，换了才重装。不给的话这一层有缓存就一直不重装
ARG INSTALL_AGY=false
ARG AGY_VERSION=
RUN if [ "$INSTALL_AGY" = "true" ]; then \
        echo "要装的 agy：${AGY_VERSION:-官方当时的最新版}" \
        && apt-get update \
        && apt-get install -y --no-install-recommends curl \
        && rm -rf /var/lib/apt/lists/* \
        && curl -fsSL https://antigravity.google/cli/install.sh | bash -s -- --dir /usr/local/bin \
        && agy --version; \
    fi

COPY target/*.jar app.jar
EXPOSE 8082

# AI 动态代理多，Metaspace 384m；堆 4g
ENV JAVA_XMS=512m \
    JAVA_XMX=4g \
    JAVA_MAX_DIRECT_MEM=512m \
    JAVA_CODE_CACHE=128m \
    JAVA_METASPACE=384m

# sh -c 支持 ${} 替换；ExitOnOOM 崩溃即退，交给 restart 拉起。
# exec 不能省：java 要顶替 sh 当 1 号进程，docker stop 的停止信号才到得了它
ENTRYPOINT ["sh", "-c", \
    "exec java \
    -Xms${JAVA_XMS} -Xmx${JAVA_XMX} \
    -XX:MaxDirectMemorySize=${JAVA_MAX_DIRECT_MEM} \
    -XX:ReservedCodeCacheSize=${JAVA_CODE_CACHE} \
    -XX:MaxMetaspaceSize=${JAVA_METASPACE} \
    -XX:+UseG1GC \
    -XX:+ExitOnOutOfMemoryError \
    -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/dumps \
    -Xlog:gc:file=/tmp/gc.log:time,uptime:filecount=3,filesize=5m \
    ${JAVA_OPTS:-} \
    -jar app.jar"]
