# 资源来源与许可

本目录下的技能与组件是「给 LinkAgent 内部动画 Agent 使用」的运行时资源，不是安装到开发助手个人目录的技能。

## 技能

- `explainer-story`、`gsap-motion`、`visual-review`：本项目原创整理。
  - 参考 HyperFrames `v0.8.221` 的讲解 / 动效 / 审片结构（`heygen-com/hyperframes`，tree SHA `f4bbbe10741bbcfe2ae866203611797e4a1999d4`），
    按离线视频场景重写，未整包复制；其遥测、云调用、在线安装与额外交互门禁均未带入。
  - 参考 GSAP 官方 skills 主干 `aed9cfd3277740755f6bfc1155c7aa645403b760`（MIT），
    并修正其把 `">"` 写成默认 position 的错误——本项目实测：省略 position 时补间接在时间轴末尾。
  - GSAP 本体随渲染侧车以本地文件分发（`vendor/gsap.min.js`，版本 3.14.2，MIT）。

## 组件

- `flow-packet`、`state-queue`：原创实现。
- `code-diff`：结构参考 HyperFrames `registry/blocks/code-diff`（Apache-2.0），
  但原版使用 CDN GSAP 并动画 `height`，本项目改为本地依赖并只动画 transform / opacity，重新做了 seek 确定性验证。
  按原许可保留归属说明，不直接复制原文件。

## 版本

资源版本写入 `manifest.json` 的 `bundleVersion`。生产不自动更新；
升级必须重新跑 check / preview / render 验证，旧会话继续固定原版本。
