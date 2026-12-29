# 其他 iOS 客户端

已有代理客户端的用户可在这里核对文件。首次使用优先走[已实测的 Scriptable 路线](iPhone.md)。下列模块只做了分发文件、配置和模拟调用检查，未逐一使用真实客户端锁屏运行。

## 找到对应文件

| 客户端 | 正式版文件 | 触发方式 |
| --- | --- | --- |
| Shadowrocket | [专用 sgmodule](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-auto-shadowrocket.sgmodule) | 快捷指令配合本地模块 |
| Loon | [plugin](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-auto.plugin) | 模块中的可配置 Cron |
| Surge | [sgmodule](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-auto.sgmodule) | Cron |
| Stash | [stoverride](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-auto.stoverride) | Cron |
| Quantumult X | [qx.conf 片段](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-auto.qx.conf) | task_local 里的定时配置 |

后四种模块的默认表达式为 `30 7 * * *`，对应每天 07:30。实际触发时间还受宿主运行状态与时区影响。Shadowrocket 和 Surge 的扩展名相同，请核对完整文件名。

## 本地控制台如何工作

- 模块通过请求匹配处理 `http://lynkco.auto/`。只有确认客户端已接管该地址时才使用。若打开陌生网页或发生外部跳转，立即关闭，不输入任何资料。
- `/dryrun` 用于检查配置，`/status` 会查询线上状态，`/run` 可能提交真实任务。不要把运行地址当作连通性测试。
- 模块引用的远程脚本可能随分支更新。下载到的模块版本和最终运行的脚本版本要分开核对。不要为排错提交登录材料、证书或抓包文件。

## 切回 Scriptable

先暂停原宿主定时和相关快捷指令。重新配置后查验当前状态，确认只保留一个每日调度入口。已有账号资料需要妥善保管。

[返回主手册](Home.md) · [版本与校验](Downloads.md)
