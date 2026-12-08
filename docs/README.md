# Gstar 录屏 · 官网

Gstar录屏 的官方网站静态页面，纯 HTML/CSS，无构建依赖，可直接托管到 GitHub Pages。

## 本地预览

```bash
python3 -m http.server 8000
# 浏览器打开 http://localhost:8000
```

## 托管到 GitHub Pages

1. 新建一个仓库，例如 `GstarRecorder`。
2. 把本目录内容推到该仓库的 `main` 分支。
3. 进入仓库 **Settings → Pages**，`Source` 选择 `Deploy from a branch`，分支选 `main`、目录选 `/ (root)`，保存。
4. 等待部署完成，访问 `https://<用户名>.github.io/GstarRecorder/`。

> `.nojekyll` 文件已包含，避免 Jekyll 忽略以 `_` 开头的文件。

## 自定义

- 文案与结构：`index.html`
- 配色与样式：`style.css`（主色 `--blue`，支付宝蓝）
- 下载链接：把页面中 `https://github.com/` 替换为你的实际 Releases 地址。
