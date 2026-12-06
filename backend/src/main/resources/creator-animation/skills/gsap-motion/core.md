# 确定性 GSAP 时间轴

## 唯一正确的骨架

```js
const tl = gsap.timeline({ paused: true });
// …所有动画都挂到 tl 上…
window.__timelines = window.__timelines || {};
window.__timelines.main = tl;
```

渲染器按帧 seek 这条时间轴，所以它必须：暂停、总长等于这一幕时长、注册在 `window.__timelines.main`。
不要用 `setTimeout`、`Date.now()`、`requestAnimationFrame` 驱动动画——逐帧截图时它们不可复现。

## position 参数（这里有一个真实踩过的坑）

`tl.to(target, vars)` 不写第三个参数时，补间接在**时间轴当前末尾**，不是接在上一个补间末尾。

```js
tl.to("#a", { x: 100, duration: 10 });
tl.to("#b", { x: 100, duration: 1 });        // 从 10 秒开始
tl.to("#c", { x: 100, duration: 1 }, ">");   // 从 1 秒开始（上一个补间末尾）
```

结论：**要用相对位置就显式写 `">"` 或 `"<"`**，不要依赖默认行为。
绝对时间点（与旁白时间码对齐）用秒数写：`tl.to("#a", {...}, 4.2)`。

## 进入 / 停留 / 退出

- 进入用 `from` 或 `fromTo`，并把 `immediateRender` 的语义想清楚：`from` 默认会在时间轴开始前就写入起始值，
  多个 `from` 作用于同一元素时后面的会覆盖前面的起始值。
- 停留不需要补间，把下一段的 position 往后排即可。
- 退出用 `to` 到 `opacity: 0` 或位移出画面，不要用 `display: none` 切——seek 到中间帧会看到突兀消失。

## 只动画 transform

允许：`x`、`y`、`scale`、`rotation`、`opacity`。
不要动画 `left`、`top`、`width`、`height`、`margin`：逐帧截图下会抖动，静态检查也会判错。

## 不要做的事

- 不要给 timeline 加自定义方法（`tl.setText(...)` 会直接报不是函数）。
- 不要用 `bounce` / `elastic` / `rough` 缓动。关键动作用 `power1.inOut` 或 `power2.out`。
- 不要无种子随机、不要 `gsap.utils.random()` 生成位置。
- 不要引入除 `./vendor/gsap.min.js` 与 `./vendor/kit.css` 之外的任何依赖。

## 可选 section

- `sections/timeline-audit.md`：写完代码后如何自查时间轴总长与事件对齐。
