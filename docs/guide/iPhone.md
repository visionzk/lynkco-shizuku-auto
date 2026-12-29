# iPhone 安装与首次检查

本页使用 **Scriptable + 系统快捷指令**。项目提供 JavaScript 脚本。已有其他宿主软件时，另见[模块清单](Modules.md)。

## 第一次导入

1. 在 iPhone 上安装 Scriptable。下载[正式版脚本 1.0.0](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-scriptable.js)，或打开[固定版本纯文本](https://raw.githubusercontent.com/zimiaonei/lynkco-shizuku-auto/ios-v1.0.0/ios/dist/lynkco-scriptable.js)复制全文。不要复制网页导航、行号或 HTML。
2. 在 Scriptable 里新建脚本，粘贴全文，命名为 **领克自动签到** 并保存。后面在快捷指令里选这个名字。
3. 先在 Scriptable 里直接打开脚本。能看到「领克自动签到 · iOS」与「配置状态」，说明已进入主页。新安装显示「尚缺必填项」时，先点「离线 Dry-run 自检」。

## 从检查到执行

| 操作 | 使用时机 |
| --- | --- |
| 离线 Dry-run 自检 | 查看本机缺项。不会联网，无法证明登录有效 |
| 配置向导（密钥 / 凭据 / 推送） | 检查自己的配置和分享选项，只使用本人有权使用的资料 |
| 短信 + 极验滑块登录（免抓包） | 需要登录时由本人完成。可能导致官方 App 下线 |
| 只读查验线上状态 | 查询签到状态、Co 积分及能量，不提交签到或分享 |
| 立即执行每日任务 | 确认账号和分享设置后执行，已完成时可能直接跳过 |

如果首次检查缺少签名配置，先看脚本主页顶部的配置项。不要使用他人提供的登录资料，也不要把迁移 JSON 发到群聊、反馈区或公开文档。

## 查看结果

先看当日任务结果，再对照能量和分享进度。确认自动化能否调用脚本时，用[快捷指令的离线检查](Shortcuts.md)，不用「强制立即重跑」。

桌面小组件读取本地摘要。小组件仍显示上次记录时，先在脚本主页检查日期和登录状态。移除小组件后，定时自动化仍需在快捷指令中管理。

[继续设置每天自动执行](Shortcuts.md) · [登录与报错排查](Troubleshooting.md)
