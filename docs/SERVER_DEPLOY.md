# 轻云签 · 部署指南

首次安装服务器 2.0.5，请从 [Wiki 部署教程](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki/Server)开始。已有实例请先阅读[备份、升级和回退](guide/Maintenance.md)。

| 现在要做什么 | 对应说明 |
| --- | --- |
| 使用预构建镜像，或从发布标签构建 | [镜像安装](guide/Server.md) · [源码部署](guide/Source.md) |
| 在电脑上访问远端，或给多台设备使用 | [SSH 转发](guide/Remote.md) · [Nginx HTTPS](guide/HTTPS.md) |
| 找到管理员入口，创建和核验邀请码 | [初始化管理后台](guide/Admin.md) · [个人定时](guide/Dashboard.md) |
| 在 Windows 运行独立 EXE | [Windows 2.0.1](guide/Windows.md) |
| 连接手机，核对跨端版本 | [车联与端云协作](guide/Vehicle.md) |
| 找不到配置文件或数据目录 | [按症状排查](guide/Troubleshooting.md) |

旧命令如在仓库根目录创建了 `.env.server`，却指定 `deploy/docker/docker-compose.ghcr.yml`，Compose 会在子目录找文件。先核对旧数据实际位置，新安装按指南把配置、编排文件和数据放在同一目录。不要重新生成已有实例的主密钥。
