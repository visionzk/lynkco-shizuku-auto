# 核验记录与已知限制

核验日期为 **2026-12-29**。以下区分维护者的实际使用反馈、本轮可复现检查和未覆盖部分。构建成功、接口可访问和真实业务入账是三个不同的结果。

## 各端验证到了哪一步

| 端与发布记录 | 维护者使用反馈 | 本轮对发布文件的检查 |
| --- | --- | --- |
| [Android 2.0.11](https://github.com/zimiaonei/lynkco-shizuku-auto/actions/runs/52328935884) | 实测到此版本 | 验签、包名、SDK、arm64、界面用语和 JVM 测试 |
| [iOS 脚本 1.0.0](https://github.com/zimiaonei/lynkco-shizuku-auto/actions/runs/50043668453) | 已实测图示的 None 方案，未记录具体系统与脚本版本 | 正式包、菜单、输入分支、完成锁、离线预演与模块文件 |
| [Windows 2.0.1](https://github.com/zimiaonei/lynkco-shizuku-auto/actions/runs/52101953703) | 旧版 1.x，未确认确切标签 | 正式 EXE 依赖检查、无窗口启动、重启、网页管理登录和邀请码验签 |
| [Server 2.0.5](https://github.com/zimiaonei/lynkco-shizuku-auto/actions/runs/52321844429) | 2.0，未细分补丁号 | 预构建镜像、源码构建、Python 服务、数据库、管理页及版本回退 |

四端主文件均已比较 GitHub、国内镜像与仓库清单，见[校验值](Downloads.md)。服务器升级使用隔离的测试数据，核对了邀请码记录留存与 SQLite 完整性。部署环境为 WSL2、Alpine 3.25.1、x86_64。6 种错误恢复输入均在停服前退出。另测 [SSH 转发](Remote.md)及本地 [Nginx HTTPS](HTTPS.md)。

[网页端设置](Dashboard.md)用本地测试账号和模拟上游验证，包括保存时间与分享选项、刷新、暂停和恢复、只读查询、手动执行、日志筛选以及生成和清除配对二维码。

## iOS 老版本为什么容易混淆

| 文件来源 | 字节 | SHA-256 前 12 位 | 输入 update 的离线结果 |
| --- | ---: | --- | --- |
| [最初 beta.1](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/tag/ios-v1.0.0-beta.1) | 174,464 | `0dc5a6a63c87` | 进入日常任务，因当日已完成而跳过 |
| [旧手册对应源码](https://github.com/zimiaonei/lynkco-shizuku-auto/blob/b56900f/ios/dist/lynkco-scriptable.js) | 198,600 | `248d4159f2ef` | 进入更新分支 |
| [正式版](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/tag/ios-v1.0.0) | 198,593 | `0441a878e1d8` | 进入更新分支 |

在 Node 中模拟 Scriptable，预置「今日已完成」并阻断网络。三份脚本各测 7 种输入。后台无输入和显式 `auto` 均命中当日完成锁，`dryrun` 都返回零网络请求。更新分支只核对分流。无法据此认定某个 iOS 版本在锁屏时一定成功或一定失败。

## 自动化检查

| 测试集 | 通过 | 跳过与原因 |
| --- | ---: | --- |
| Android 本地 JVM | 396 | 1 项，当前 Windows 环境无法创建测试符号链接 |
| Python 任务与车辆模块 | 133 | 0 |
| 服务端与桌面模块 | 167 | 0 |
| iOS Node 测试 | 29 | 1 项，未提供本地对照 APK 或参考文件 |

未使用真实账号发短信、签到、分享、执行车控或路测。未复验 Windows 原生托盘、其他 iOS 客户端锁屏执行、ARM 服务器或公网 HTTPS。请按页面标明的范围使用。

[发布文件校验](Downloads.md) · [快捷指令图解](Shortcuts.md) · [回到手册](Home.md)
