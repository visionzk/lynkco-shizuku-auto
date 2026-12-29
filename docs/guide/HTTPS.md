# 用 Nginx 提供 HTTPS 入口

需要多台设备访问时，可在部署主机上用 Nginx 接收 HTTPS，将请求转给 `127.0.0.1:8100`。个人从电脑管理服务器可直接用[SSH 转发](Remote.md)。本页验证到本地代理、证书校验、管理登录与安全 Cookie。

## 需要提前准备

- 已按[镜像方案](Server.md)运行的 2.0.5 实例、同一主机的 Nginx、自己管理的域名和对应证书。先[停机备份](Maintenance.md)再修改已有实例。
- 准备访问设备信任的完整证书链和私钥，确认域名与证书匹配。本轮在隔离环境使用测试域名和本地测试证书，没有申请生产证书或向公网开放端口。
- 先确定哪些设备可以访问用户页和 `/admin`。仓库模板代理整个站点，管理页也会随站点提供。不要把管理后台或容器的 8100 端口无条件开放给公网。

## 将应用地址和代理配置对齐

1. 在原 `.env.server` 修改下列两项。`cloudcheck.test` 是测试域名，实际使用时替换成你的域名。保留原有主密钥、管理员令牌和其他设置。
2. 在部署目录执行 `docker compose config --quiet`。确认通过后执行 `docker compose up -d --wait --wait-timeout 120`，让服务使用新配置。
3. 使用仓库的 [Nginx 站点模板](../../deploy/nginx/lynkco-web.conf.example)，将模板中的示例域名、证书链和私钥路径逐一换成实际值。在 Nginx 的 `http` 配置内加载。检查模板里的 HSTS 和子域范围是否适合自己的站点。
4. 本轮 Nginx 1.30.9 提示 `listen … http2` 已弃用。支持[独立 HTTP/2 指令](https://nginx.org/en/docs/http/ngx_http_v2_module.html)的版本，可从两条 TLS 监听指令里移除 `http2`，并在同一个服务器段另写一行 `http2 on;`。旧版本请核对其支持范围。
5. 用 `nginx -t` 检查实际加载的配置文件。通过后再重载。采用独立主配置文件时，检查和重载需使用同一个 `-c` 路径。[Nginx 命令参数](https://nginx.org/en/docs/switches.html)

```dotenv
PUBLIC_BASE_URL=https://cloudcheck.test
COOKIE_SECURE=true
```

## 如何验收

| 检查项 | 隔离测试结果 |
| --- | --- |
| HTTP 访问 `/admin` | 301 跳转到相同路径的 HTTPS 地址 |
| HTTPS 访问 `/`、`/admin`、`/api/health` | 证书校验通过，均返回 200 |
| 登录管理员再查询后台概览 | 登录和概览均返回 200，会话 Cookie 带 Secure 属性 |

测试只绑定回环地址 18080 和 18443，将客户端标准端口映射到对应监听端口。上线前还需独立验证域名解析、网络访问范围、证书续期和手机访问。不应通过关闭证书验证排错。

[返回部署](Server.md) · [手机联动](Vehicle.md) · [查看验证范围](Verification.md)
