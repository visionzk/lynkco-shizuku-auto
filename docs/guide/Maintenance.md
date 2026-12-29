# 备份、升级与回退

适用按[预构建镜像教程](Server.md)部署的 `$HOME/cloudcheck`。已在同一测试主机用邀请码记录验证 2.0.4 → 2.0.5 → 2.0.4，随后再升到 2.0.5。

## 先做停机备份

确认没有运行中的任务。全程在同一个 Linux root 终端执行。`.env.server` 和 `data/lynkco_server.db` 需成对保管。重建 `SERVER_MASTER_KEY` 无法解开旧密钥保护的数据。备份含密钥，请离线妥善保管。

```sh
umask 077
cd "$HOME/cloudcheck" &&
backup="$HOME/cc-$(date +%Y%m%d-%H%M%S).tgz" &&
test ! -e "$backup" &&
docker compose down &&
tar -czf "$backup" compose.yaml .env.server data &&
tar -tzf "$backup" | grep -Fx data/lynkco_server.db &&
printf 'Backup: %s\n' "$backup"
```

看到数据库名和备份路径再继续。若只做备份，在原目录执行 `docker compose up -d --wait --wait-timeout 120` 恢复服务。有报错先停下排查。

## 从 2.0.4 升到 2.0.5

完成上述停机备份后，确认原配置使用 2.0.4，再执行下面整段。

```sh
(
set -eu
cd "$HOME/cloudcheck"
test -s "$backup"
grep -Fq 'cloudcheck:2.0.4' compose.yaml
sed -i 's|cloudcheck:2\.0\.4|cloudcheck:2.0.5|' compose.yaml
grep -Fq 'cloudcheck:2.0.5' compose.yaml
docker compose config --quiet
docker compose pull
docker compose up -d --wait --wait-timeout 120
curl -fsS http://127.0.0.1:8100/api/health
)
```

确认版本为 2.0.5，`ok` 与 `db_ok` 为 `true`。用原管理员令牌登录，核对记录和任务开关。

## 需要恢复时

只用本人生成且可信的备份。换过终端时，先把 `backup` 设为实际的绝对路径。确认清单内含 `compose.yaml`、`.env.server` 和 `data/`。

```sh
test -r "$backup" && tar -tzf "$backup"
```

先解包检查，再停服务并保留升级后的目录。新记录不会自动合并进旧数据库。

```sh
backup="$backup" sh -eu <<'RESTORE' && cd "$HOME/cloudcheck"
umask 077
cd "$HOME"
case "$backup" in /*) ;; *) exit 1 ;; esac
file=$(readlink -f "$backup")
case "$file" in "$HOME/cloudcheck/"*) exit 1 ;; esac
test -f "$file"
test -s "$file"
tmp=$(mktemp -d "$HOME/cc-restore.XXXXXX")
tar -xzpf "$file" -C "$tmp"
test -s "$tmp/compose.yaml"
test -s "$tmp/data/lynkco_server.db"
test -s "$tmp/.env.server"
(cd "$tmp" && docker compose -p cc-restore config --quiet)
old="cloudcheck-before-restore-$(date +%Y%m%d-%H%M%S)"
test ! -e "$old"
(cd cloudcheck && docker compose down)
mv cloudcheck "$old"
mv "$tmp" cloudcheck || { mv "$old" cloudcheck; exit 1; }
cd cloudcheck
docker compose up -d --wait --wait-timeout 120
curl -fsS http://127.0.0.1:8100/api/health
RESTORE
```

首行的 `cd` 会在恢复成功后执行，让终端离开已改名的旧目录。确认版本和数据都已恢复。切勿把旧镜像直接接到新数据库上。

[部署指南](Server.md) · [查看本次实测结果](Verification.md)
