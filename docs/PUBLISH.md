# 发布到 GitHub

本文面向维护者。使用者只需要 README 里的部署方式，不需要看这里。

---

## 方式一：网页建仓库 + 命令行推

1. 打开 <https://github.com/new>
2. 仓库名填 `12306Helper`，不要勾选 "Add a README / .gitignore / license"
3. 本地执行（把 `<用户名>` 换成实际账号）：

```bash
git remote add origin https://github.com/<用户名>/12306Helper.git
git push -u origin main
```

认证用 **Personal Access Token**（GitHub → Settings → Developer settings → Personal access tokens → Tokens (classic)，勾选 `repo`）。用户名处填 GitHub 账号，密码处粘贴 Token。

---

## 方式二：gh CLI

```powershell
winget install --id GitHub.cli
gh auth login
gh repo create 12306Helper --public --source=. --remote=origin --push
```

---

## 方式三：已有仓库时修改远端

```bash
git remote set-url origin https://github.com/<用户名>/12306Helper.git
git push -u origin main
```

---

## 推送前检查

```bash
git log --oneline
git status
mvn -B test
docker compose config
```

---

## 推送后

1. 在仓库的 Actions 页面确认 workflow 已启用，`ci.yml` 会在每次推送时跑测试与冒烟启动。
2. 仓库简介可以写：

   `12306 抢票服务（无界面 / Docker / NAS），扫码登录 · 定时开抢 · 抢到即停待支付 · 邮件与微信通知`

---

# 发布镜像到 Docker Hub

镜像名 `baymax9799/12306helper`，与 `.env.example` 的 `IMAGE` 对应。两条路线选一条。

## 路线一：本机构建后推

```bash
docker login -u baymax9799
docker build --build-arg MAVEN_MIRROR=https://maven.aliyun.com/repository/public \
  -t baymax9799/12306helper:latest .
docker push baymax9799/12306helper:latest
```

首次推送会在 Docker Hub 自动创建仓库，默认可见性可能是 Private，需要到 `https://hub.docker.com/r/baymax9799/12306helper/settings` 改为 Public。

## 路线二：GitHub Actions

CI 定义在 `.github/workflows/docker-publish.yml`，两种触发：

- **push 到 main**：构建并推 `latest` 和 `main`
- **推 `v*` tag**：构建并推 `latest` 和该 tag

纯文档改动不会触发构建（`paths-ignore` 中排除了 `**.md`、`docs/**` 等）。

配置步骤：

1. Docker Hub → Account settings → Personal access tokens → Generate new token，权限 Read & Write，复制（只显示一次）。
2. GitHub 仓库 → Settings → Secrets and variables → Actions：
   - **Variables** 页签：`DOCKERHUB_USERNAME` = `baymax9799`
   - **Secrets** 页签：`DOCKERHUB_TOKEN` = 上一步的 token
3. 之后每次 `git push origin main` 都会自动构建镜像；需要固定版本时再打 tag：

```bash
git tag -a v0.3.0 -m "本次改了什么"
git push origin v0.3.0
```

同名 tag 不能重复推送：发新版换号（`v0.3.1`），或先 `git push origin --delete v0.3.0` 再重打。也可以在 Actions 页手动 Run workflow，此时版本标签为分支名（如 `main`），`latest` 照常更新。

## 发布后核对

```bash
docker manifest inspect baymax9799/12306helper:latest
```

或直接调 API：

```bash
curl -s https://hub.docker.com/v2/repositories/baymax9799/12306helper/tags/ | head -c 400
```

---

## 清理历史标签

早期 CI 配错了，产出过 `main`、`main-browser`、`browser` 这类按分支或构建方式命名的标签，已经废弃。它们在 Docker Hub 网页上可以删：

打开 `https://hub.docker.com/r/baymax9799/12306helper/tags`，勾选这些标签，点 Delete。

保留的只要 `latest` 和 `v*` 版本号。

API 删除需要带认证（`-u 用户名:token`），匿名请求返回 401：

```bash
curl -X DELETE -u 用户名:token \
  https://hub.docker.com/v2/repositories/baymax9799/12306helper/tags/main/
```