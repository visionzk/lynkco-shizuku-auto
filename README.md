<p align="center"><img src="server/static/favicon.svg" width="64" alt="轻云签"></p>

# 领克自动签到 · 轻云签

领克车主的个人自动化工具。用手机完成每日签到和文章分享，或让常开的电脑、自建服务器负责定时任务。车况与原车通知按需使用。

**[使用手册（Wiki）](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki)　·　[服务器部署](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki/Server)　·　[版本与校验](docs/guide/Downloads.md)　·　[常见问题](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki/Troubleshooting)**

> 本项目与领克、吉利官方无关联。直连登录可能使官方 App 下线，影响数字钥匙或控车。依赖官方 App 的安卓主力机可先了解 Shizuku 控屏模式。使用前请阅读[账号与车辆安全说明](docs/TERMS.md)。

## 选一个运行端

| 使用场景 | 下载或部署 | 从这里开始 |
| --- | --- | --- |
| 安卓手机，保留官方 App 操作流程 | [APK 2.0.12](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/v2.0.12/lynkco-shizuku-auto-v2.0.12-arm64.apk) · [国内镜像](https://cnb.cool/zimiaonei/lynkco-shizuku-auto/-/releases/download/v2.0.12/lynkco-shizuku-auto-v2.0.12-arm64.apk) | [Shizuku 控屏](docs/guide/Android.md) |
| 安卓独立直连，或绑定已有服务 | 同一 APK，Android 10+，arm64 | [选模式与配置定时](docs/guide/Android.md) |
| iPhone，每天到点运行脚本 | [Scriptable 1.0.0](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-scriptable.js) · [国内镜像](https://cnb.cool/zimiaonei/lynkco-shizuku-auto/-/git/raw/fb0a76dcc70e7d2a5a0323922eb28a244a710bd3/ios/dist/lynkco-scriptable.js) | [导入脚本](docs/guide/iPhone.md) · [快捷指令图解](docs/guide/Shortcuts.md) |
| 常开的 Windows 电脑 | [64 位 EXE 2.0.1](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/win-v2.0.1/CloudCheck-win-v2.0.1-win64.exe) · [国内镜像](https://cnb.cool/zimiaonei/lynkco-shizuku-auto/-/releases/download/win-v2.0.1/CloudCheck-win-v2.0.1-win64.exe) | [启动与登录](docs/guide/Windows.md) |
| 自己管理 Linux 主机或 WSL2 | `ghcr.io/zimiaonei/cloudcheck:2.0.5` | [Docker 部署](docs/guide/Server.md) · [升级回退](docs/guide/Maintenance.md) |
| 需要命令行或想了解实现 | [Python 源码](src/lynkco) | [离线预演](docs/guide/Python.md) · [技术路线](docs/guide/Architecture.md) |

## 第一次使用

1. **只选一处定时。** 先关闭其他设备上的同类任务，确认由哪台设备执行。
2. **先查状态。** 如果只想签到，先关掉分享。签到看能量与当日记录，分享看任务进度与 Co 积分。
3. **再开定时。** 到点后查执行记录。遇到「待核对」先看结果，避免连续重跑。

端云原车通知需要服务器 **2.0.5**。Windows 2.0.1 缺少这项接口，详见[跨端兼容与车联说明](docs/guide/Vehicle.md)。

## 手册和维护

- [仓库版手册](docs/guide/Home.md) · [快速入门 PDF](docs/pdf/quick-start.pdf) · [多端使用手册 PDF](docs/pdf/user-guide.pdf) · [部署与运维 PDF](docs/pdf/server-guide.pdf)
- [旧版 iOS 迁移](docs/guide/Shortcuts.md) · [其他 iOS 客户端](docs/guide/Modules.md) · [后台与通知](docs/guide/Tasks.md)
- [验证范围与已知限制](docs/guide/Verification.md) · [历次发布](https://github.com/zimiaonei/lynkco-shizuku-auto/releases) · [反馈问题](https://github.com/zimiaonei/lynkco-shizuku-auto/issues)

<details>
<summary>界面预览 · iPhone 自动化与 Windows 登录页</summary>

<img src="docs/assets/ios-shortcut.jpg" alt="快捷指令每天调用领克自动签到，输入为 None" width="22%"> <img src="docs/assets/windows-signin.png" alt="Windows 2.0.1 本地服务登录页" width="74%">

</details>

<details>
<summary>关于项目与支持</summary>

仅限个人学习和自用，禁止收费代签、商业托管或未经授权使用他人车辆。项目说明、完整条款及组件致谢见[使用须知与项目声明](docs/TERMS.md)。如愿支持维护，可点 Star 或查看[自愿赞赏](docs/assets/sponsor-qr.jpg)。

</details>
