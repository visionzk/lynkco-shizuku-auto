# 从下载到第一次检查

先选一个运行端。同一个账号在多个地方重复登录或定时，可能导致原会话失效、重复提交任务。依赖手机钥匙时，先确认换端登录的影响。

## 先下载，再看一个结果

| 设备 | 第一步 | 如何判断已准备好 |
| --- | --- | --- |
| 安卓手机 | [下载 APK](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/v2.0.11/lynkco-shizuku-auto-v2.0.11-arm64.apk)，只签到可选「极简纯签到」 | 控屏方案确认 Shizuku 授权和 Shell 探活。直连方案先查登录状态 |
| iPhone | [下载脚本](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-scriptable.js)，在 Scriptable 保存为「领克自动签到」 | 脚本主页可打开。先做「离线 Dry-run 自检」，再按提示补齐所缺配置 |
| Windows | [下载 EXE](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/win-v2.0.1/CloudCheck-win-v2.0.1-win64.exe)，在独立目录按[启动说明](Windows.md)运行 | 本机服务的 `/api/health` 显示 `ok` 和 `db_ok` 为 `true` |
| 自建服务器 | 按[部署指南](Server.md)启动 2.0.5 | 用 `/admin` 配置服务，普通用户从根地址注册或登录 |

## 第一次定时

- **安卓单机**　进入「设置 → 本机定时闹钟与后台保活」。保存时间后运行「1 分钟定时自检」。它只检查唤起流程。
- **iPhone**　建立每天自动化，添加 Scriptable 的 Run Script，输入选 **None**。按[截图](Shortcuts.md)复查脚本名和开关。
- **网页端**　打开「调度、推送与外观」，选择时段，保存后刷新核对。仅签到时关闭「启用每日分享上报」。
- **已有云端任务**　先确认由谁执行。手机仅用于联动时，在服务端管理任务。

## 到点之后

| 想核对的结果 | 以什么为准 |
| --- | --- |
| 签到 | 当日签到记录和能量 |
| 分享 | 当日分享任务进度与 Co 积分 |
| 定时是否触发 | 本机执行记录或服务端的「定时调度」日志 |

遇到「待核对」先查记录。不要公开验证码、授权令牌、配对二维码或车架号。项目与汽车厂商无关联。

[全部教程](Home.md) · [常见问题](Troubleshooting.md) · [核验范围](Verification.md) · [使用须知](../TERMS.md)
