# 开发与发布规范

这是给写这个仓库的 AI / 协作者看的规矩，也提醒人。

## 发布前必须本地验证（最重要）

`git push` 到 `main` 会立即触发 GitHub Actions 构建镜像并推到 Docker Hub，
打 `v*` tag 会额外产出版本标签。所以**改完代码不能直接 push**，必须先：

1. **本地构建**：`mvn -B -s <settings> package`
2. **本地跑测试**：`mvn -B -s <settings> test`，必须全绿（当前 110 个测试）
3. **本地启动服务**，用真实浏览器**实际点一遍交互**，尤其是：
   - 弹窗的打开 / 关闭（点按钮、点遮罩、点 ×）
   - 二维码的展开 / 收起
   - 短信登录的展开 / 收起
   - 任何新增的点击、切换、开关
   - `check_design` 只量静态渲染，抓不到「点不开 / 关不掉」这类交互 bug

只有三步都通过，才能 push 并打 tag。

## 已知的坑

- **`hidden` 属性会被 `display: flex` 覆盖**。弹窗、下拉这类靠 `hidden` 显隐的元素，
  如果外层或自身设了 `display: flex/grid/block`，`hidden` 会失效、永远显示。
  统一用 `[hidden] { display: none !important; }` 兜底。
- **容器里 uid 1000 写不进 `/app`**。日志、临时文件要写到挂载的 `/data`。
- **测试里不要写死日期**（如 `2026-12-03`），会随日子过期。用 `LocalDate.now().plusDays(...)`。
- **PowerShell 内联 `git commit -m` 处理不了中文和花括号**，用 `-F` 文件或 Node 脚本。

## 版本号与 CHANGELOG

- 每次改动都要升版本号（`pom.xml` 的 `<version>`）并更新 `CHANGELOG.md`。
- CHANGELOG 是公开记录，按「修复 / 新增 / 改动」分类，写清楚「之前什么样、现在什么样」。
- 打对应 `v*` tag 并 push。

## 文档语气

README、CHANGELOG、PUBLISH 这些项目文档里，不要出现「我建议」「别人复现」这类
对话式措辞，写成中性的说明。
