# 轻云签使用手册

第一次使用先看[快速入门](QuickStart.md)，再按设备选择教程。换版本前核对[下载文件与校验值](Downloads.md)。

[快速入门 PDF](../pdf/quick-start.pdf) · [多端使用手册 PDF](../pdf/user-guide.pdf) · [部署与运维 PDF](../pdf/server-guide.pdf)

## 按设备选方案

| 我想做什么 | 推荐阅读 | 先确认 |
| --- | --- | --- |
| 安卓主力机上只签到 | [Android 安装与模式](Android.md) | 已安装官方 App，可使用 Shizuku |
| 安卓单机定时、查看记录 | [定时与结果核对](Tasks.md) | 直连登录可能影响官方 App |
| iPhone 每天自动运行 | [安装脚本](iPhone.md) → [快捷指令](Shortcuts.md) | 在 Scriptable 里先完成首次配置 |
| 电脑常开，使用 Windows | [Windows 版](Windows.md) | 有可写的数据目录 |
| 自己托管定时任务 | [部署](Server.md) → [管理后台](Admin.md) → [设置定时](Dashboard.md) | 需要长期运行的服务和备份 |
| 在电脑上检查脚本配置 | [Python 离线预演](Python.md) | 不需要真实账号 |

## 用一次手动检查判断是否就绪

1. 验证你下载的文件与[版本清单](Downloads.md)相符。一个免费签到任务不需要开通远程车控。
2. 先看当前登录状态与今日记录。需要官方 App 保持在线时，先评估换端登录的影响。
3. 选一个执行端。开启分享前确认你希望使用的分享方式，控屏方案可能真的发送微信消息。
4. 查收两项结果。签到看当日状态与能量，分享看任务进度与 Co 积分。遇到「待核对」时先查记录。

## 按问题继续

- **升级老版本**　[iPhone 旧脚本](Shortcuts.md) · [服务端备份与回退](Maintenance.md) · [其他 iOS 模块](Modules.md)
- **管理远程主机**　[SSH 转发](Remote.md) · [Nginx HTTPS](HTTPS.md) · [源码构建与原生部署](Source.md)
- **查车或换手机**　[车联与端云配对](Vehicle.md) · [常见问题](Troubleshooting.md)
- **了解实现**　[技术路线](Architecture.md) · [核验记录](Verification.md) · [使用须知](../TERMS.md)

> 本手册对应 Android 2.0.11、iOS 脚本 1.0.0、Windows 2.0.1 和服务器 2.0.5。各端单独发布，版本号无需一致。
