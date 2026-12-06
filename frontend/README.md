# LinkAgent 前端

从项目根目录按[本地开发步骤](../README.md#开发)配置后端和代理。在本目录执行 `npm ci` 安装依赖，`npm run dev` 启动热更新，`npm run build-only` 构建静态文件。

- `src/app` 存放应用路由、全局状态和布局样式。
- `src/features` 按业务放置页面、组件、接口和状态。
- `src/shared` 存放可跨业务复用的组件、HTTP 客户端和工具。

通过 Docker 预览时，在项目根目录运行 `docker compose up -d --no-deps --build frontend` 更新前端镜像。需要直接读取本机 `dist` 时，使用 `deploy/compose.frontend.yml`。
