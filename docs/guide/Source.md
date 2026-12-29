# 从源码部署

适用 `server-v2.0.5`。以下两条路线共用源码和首次配置，**二选一**。如果已启动[预构建镜像](Server.md)，请不要再用同一端口启动另一套服务。

## 下载指定版本

需安装 Git、OpenSSL、curl。路线 A 全程使用同一个 root 终端。路线 B 使用有目录写权限的账户。`--branch` 指向发布标签，便于复现版本。

```sh
repo=https://github.com/zimiaonei/lynkco-shizuku-auto.git
git clone --depth 1 --branch server-v2.0.5 "$repo" cloudcheck-src &&
cd cloudcheck-src
```

进入刚创建的 `cloudcheck-src`，确认没有旧的 `.env.server` 或业务数据。以下命令只用于首次生成配置。

```sh
(
set -eu
umask 077
test ! -e .env.server
master=$(openssl rand -base64 32)
admin=$(openssl rand -hex 24)
{
  echo 'RUN_MODE=self_hosted'
  echo 'PUBLIC_BASE_URL=http://127.0.0.1:8100'
  echo 'COOKIE_SECURE=false'
  echo 'REQUIRE_INVITE_CODE=true'
  printf 'SERVER_MASTER_KEY=%s\n' "$master"
  printf 'SERVER_ADMIN_TOKEN=%s\n' "$admin"
} > .env.server
chmod 600 .env.server
)
```

## A　Docker 本地构建

需要 Docker 和 Compose。使用仓库根目录的 `docker-compose.yml`，在刚才的 root 终端内运行。

```sh
(
set -eu
mkdir -m 700 data
chown 10001:10001 data
docker compose config --quiet
docker compose up -d --build --wait --wait-timeout 120
curl -fsS http://127.0.0.1:8100/api/health
)
```

确认 `runtime_mode` 为 `docker`。停止时在项目目录执行 `docker compose down`。数据保留在当前目录的 `data/`。

## B　Python 原生前台服务

验证环境为 Alpine Linux、Python 3.14.11。在可写的源码目录使用独立虚拟环境运行。该方式无需创建容器，也不应执行上面的容器目录属主变更。

```sh
python3 -m venv .venv
.venv/bin/python -m pip install -r requirements-server.txt
.venv/bin/python -m uvicorn server.main:app --host 127.0.0.1 --port 8100 --env-file .env.server
```

保持终端打开，从另一个终端执行 `curl -fsS http://127.0.0.1:8100/api/health`。应看到 `runtime_mode` 为 `source`，数据库在 `data/lynkco_server.db`。结束前台服务用 Ctrl+C。

这次验证到进程启动、数据库和管理页访问。未在具体 NAS、ARM 主机、systemd 开机自启或公网反向代理环境复测。

[管理后台](Admin.md) · [备份与恢复](Maintenance.md)的脚本仅适用于预构建镜像的 `$HOME/cloudcheck` 布局。
