# Docker 部署轻云签

适用服务器 **2.0.5**。已在 WSL2 独立的 Alpine Linux x86_64 环境，使用 Docker Engine 29.10.2 和 Compose 5.8.1 完成安装与重启。以下步骤使用官方仓库发布的预构建镜像。

## 新安装前检查

- 需要 Docker、支持 `up --wait` 的 Compose、curl、OpenSSL 和空闲的 8100 端口。本页全程在同一个 root 终端执行。数据目录属主为 10001，切换用户还会改变 `$HOME`。
- 在 Linux 文件系统上操作。WSL2 也将数据放在 Linux 家目录。已部署的用户请直接看[备份与升级](Maintenance.md)。
- 只监听主机 `127.0.0.1:8100`。本页适用于本机访问。不要将该 HTTP 配置或管理端口直接暴露到公网。

## 从空目录启动

在同一终端执行下面整段。若 `cloudcheck` 目录已存在就停下，避免覆盖旧配置。生成的密钥只写入本机文件。镜像固定到 2.0.5。

```sh
(
set -eu
umask 077
mkdir "$HOME/cloudcheck"
cd "$HOME/cloudcheck"
base=https://raw.githubusercontent.com/zimiaonei/lynkco-shizuku-auto/server-v2.0.5
curl -fLsS "$base/deploy/docker/docker-compose.ghcr.yml" -o compose.yaml
sed -i 's|cloudcheck:latest|cloudcheck:2.0.5|' compose.yaml
grep -q 'cloudcheck:2.0.5' compose.yaml
mkdir -m 700 data
chown 10001:10001 data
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
docker compose config --quiet
docker compose pull
docker compose up -d --wait --wait-timeout 120
curl -fsS http://127.0.0.1:8100/api/health
)
```

## 读懂返回值

| 字段 | 干净环境观察到的结果 |
| --- | --- |
| `ok`、`db_ok` | 均为 `true`，服务和数据库可用 |
| `version`、`runtime_mode` | `2.0.5`、`docker` |
| `scheduler_running` | `true`，调度进程已运行 |
| `secrets_ready` | 首次为 `false`，仍需配置业务所需资料 |

网页启动后，管理入口是 `http://127.0.0.1:8100/admin`，用户入口是 `http://127.0.0.1:8100/`。不要把服务启动成功当作领克账号登录成功。

## 再次检查与启停

在部署主机的同一 root 账户下，检查编排文件、运行中的服务名和健康状态。

```sh
cd "$HOME/cloudcheck" &&
docker compose config --quiet &&
docker compose ps --services --status running
curl -fsS http://127.0.0.1:8100/api/health
```

正常时可以看到 `lynkco-web` 和健康检查结果。若端口有响应但没有相应的服务名，先核对是否访问了其他实例。

维护前确认没有任务在运行。下面的命令会中断访问，再按原目录的配置重新创建容器。只需要停服时，进入部署目录后单独运行 `docker compose down`。

```sh
cd "$HOME/cloudcheck" &&
docker compose down &&
docker compose up -d --wait --wait-timeout 120 &&
curl -fsS http://127.0.0.1:8100/api/health
```

重新登录后台，确认原有记录可见。测试实例重新启动后，两条邀请码记录均在，数据库完整性检查通过。升级或移动数据前另做[停机备份](Maintenance.md)。

[电脑远程管理](Remote.md) · [Nginx HTTPS](HTTPS.md) · [管理后台与注册](Admin.md) · [源码构建和原生启动](Source.md) · [排查路径错误](Troubleshooting.md)
