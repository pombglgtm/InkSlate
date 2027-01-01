# InkSlate 图解源文件

在浏览器中打开 [index.html](index.html)，用页首的 01–10 切换画面。画面由本地 JavaScript 生成 SVG，直接打开即可预览，不需要 Android 编译环境、本地服务器或外部图床。文案与构图用于解释操作，画面中的题目、笔迹和图标为示意。

## 修改画面

- [scenes.js](scenes.js) 中的每个 `art` 函数对应一张图。画布按 1536 × 864 逻辑像素设计，函数名也是输出 PNG 的文件名。
- [drawing.js](drawing.js) 定义配色、图标路径、笔迹、课件、公式和共用的 SVG 元素。积分限、幂次、分数线和分子分母分别定位。修改题目时请一起核对换元、错解、订正和搜索结果。
- `badge-*.svg` 是 README 顶部的五个独立徽章，直接修改 SVG 文本和宽度即可。它们不参与 PNG 渲染。
- 中文优先用 Microsoft YaHei UI 和楷体，公式与笔迹使用 Cambria、Ink Free 等系统字体，具体回退顺序见 `drawing.js`。项目不附字体。不同平台的字宽、基线和抗锯齿可能有差异，重新输出前请放大检查字形与间距。

| 编号 | 图解 | 编号 | 图解 |
| --- | --- | --- | --- |
| 01 | 封面与错题学习 | 06 | 页面留白 |
| 02 | 笔盒与书写 | 07 | 导出范围 |
| 03 | PDF 阅读 | 08 | 框选摘录与双向跳转 |
| 04 | 两种分屏方向 | 09 | 摘录备注与搜索 |
| 05 | 离线存储与备份 | 10 | 书库与回收站 |

## 生成 PNG

[render.cjs](render.cjs) 使用 Node.js 和 Playwright 的 Chromium。制图环境为 Node.js 24、Playwright 1.62.1。请在独立的工具目录准备好依赖与浏览器，让 Node 能解析 `playwright` 模块。也可以在包含这些工具的现有环境里运行。以下命令从项目根目录执行。

```sh
# 重新渲染全部十张图
node docs/illustrations/render.cjs

# 只渲染指定的两张图
node docs/illustrations/render.cjs 06 07
```

若使用独立的依赖目录，可将 `NODE_PATH` 设为其 `node_modules` 目录。默认使用 Playwright 配套的 Chromium，也可以将 `INK_BROWSER` 指向本机兼容的 Chromium 可执行文件。脚本在离线浏览器上下文中打开本地页面，等待字体就绪，以 2 倍像素密度直接渲染 3072 × 1728 的 PNG。

输出写入 [版本图目录](../images/v1.2.0/)，会覆盖所选编号的同名 PNG。脚本检查画布尺寸、越界文字和输出分辨率。请继续人工核对图内标签、箭头、公式与界面名称，再查看 [README](../../README.md) 的窄屏效果。历史原图保存在上一级图片目录，脚本不会重写它们。
