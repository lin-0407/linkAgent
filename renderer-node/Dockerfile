# 模板渲染侧车：Node + 无头 Chrome，只做「HTML → 无声片段」。
# 与主渲染器分开镜像，是为了让 python 渲染链路不被 300MB 的浏览器依赖拖累。
FROM node:22-bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive \
    PUPPETEER_CACHE_DIR=/opt/browsers \
    RENDER_WORK=/work

# Chromium 的运行库 + 中日韩字体：缺字体会让中文渲染成方框，这种错误在成片里很难回溯。
# tini 做 1 号进程：超时被 SIGKILL 的 Chrome 会失去父进程，没有 reaper 就会变成僵尸进程一直占 PID。
# 源可切换：默认仍是官方源；国内直连 deb.debian.org 实测会卡住十几分钟，
# 需要时用 build arg 换成镜像站即可，和 backend 的 APT_UBUNTU_MIRROR 是同一套做法。
ARG APT_DEBIAN_MIRROR=http://deb.debian.org
RUN if [ "$APT_DEBIAN_MIRROR" != "http://deb.debian.org" ]; then \
        sed -i "s|http://deb.debian.org|${APT_DEBIAN_MIRROR}|g" \
            /etc/apt/sources.list /etc/apt/sources.list.d/*.sources 2>/dev/null || true; \
    fi \
    && apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 update \
    && apt-get -o Acquire::Retries=3 -o Acquire::http::Timeout=30 install -y --no-install-recommends \
        ca-certificates curl ffmpeg fonts-noto-cjk tini \
        libnss3 libnspr4 libatk1.0-0 libatk-bridge2.0-0 libcups2 libdrm2 \
        libxkbcommon0 libxcomposite1 libxdamage1 libxfixes3 libxrandr2 libgbm1 \
        libpango-1.0-0 libcairo2 libasound2 libatspi2.0-0 \
    && rm -rf /var/lib/apt/lists/*

# HOME 固定：hyperframes 只认 ~/.cache/hyperframes/chrome，切成非 root 后 HOME 会变。
ENV HOME=/opt/home

WORKDIR /app
COPY package.json ./
RUN npm install --omit=dev --no-audit --no-fund

# 浏览器装进 HOME 指向的目录（hyperframes 只认 ~/.cache/hyperframes/chrome），
# 并把 HOME 固定下来：切成非 root 用户后 HOME 会变，找不到浏览器就会在运行期重新下载。
RUN mkdir -p /opt/home && node node_modules/hyperframes/bin/hyperframes.mjs browser ensure

COPY vendor/gsap.min.js /opt/vendor/gsap.min.js
COPY vendor/kit.css /opt/vendor/kit.css
COPY server.mjs ./server.mjs
COPY lib.mjs ./lib.mjs

RUN mkdir -p /work && useradd --create-home --uid 10001 renderer \
    && chown -R renderer:renderer /work /app /opt
USER renderer

EXPOSE 8099
# tini 接管 1 号进程：被强杀的 Chrome 交给它回收，避免长跑后僵尸进程堆积。
ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["node", "server.mjs"]
