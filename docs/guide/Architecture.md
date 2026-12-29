# 技术路线与任务流向

选择部署方式时先回答两个问题。哪台设备每天负责触发任务？登录状态和执行记录保存在什么地方？一部手机可以用来查看另一台设备执行的结果。

## 四条主要路线

| 路线 | 谁触发、谁执行 | 依赖与限制 |
| --- | --- | --- |
| Android 控屏 | 本机闹钟唤起前台服务，经 Shizuku 操作官方 App | 依赖授权、画面和页面布局。转发可能实际发出消息 |
| Android 直连 | 本机闹钟调用协议引擎，查询并提交任务 | 本机维护会话，重新登录可能影响官方 App |
| iPhone | 个人自动化调用 Scriptable，脚本读取本机状态并决定是否执行 | 依赖系统调度和脚本权限。小组件只展示摘要 |
| Windows 或自建服务 | 服务端调度器选出到期账号，任务执行器处理任务，结果写入本实例 | 电脑或服务器需要保持运行。手机端可通过绑定查看 |

[Python 命令行](Python.md)还可以按需单次运行。长期调度与人工排查要分开，避免多处重复执行。

## 一次任务经过哪些步骤

1. **触发。** [安卓闹钟](../../android/app/src/main/java/io/github/lkyauto/lynkco/scheduler/DailyAlarmScheduler.kt)、[Scriptable 入口](../../ios/src/hosts/scriptable_app.js)或[服务端调度器](../../server/services/scheduler.py)收到运行信号。到点只表示进入执行流程。
2. **决定执行位置。** [Android 分发器](../../android/app/src/main/java/io/github/lkyauto/lynkco/engine/ExecutionDispatcher.kt)按单机引擎选择控屏或直连。处于云端联动时会跳过本机引擎，服务端按自己的计划运行。
3. **执行和复查。** [iOS 每日流程](../../ios/src/core/runner.js)检查本机当日完成记录。[服务端执行器](../../server/services/task_executor.py)处理到期任务。签到与分享各有独立状态，遇到不确定的回执先查询。
4. **保留结果。** 以执行端的当日记录和上游实际进度为准。跨设备不要假设有一把共享的防重复锁。

## 服务端与移动端

- [Windows 桌面入口](../../server/desktop_win.py)启动内置网页服务。Docker 和 Python 原生方式使用[同一应用入口](../../server/main.py)。实际功能取决于各自发布时打包的代码。
- [扫码配对](../../server/services/mobile_pair.py)建立短时会话。服务端保存实例配置和数据库，换手机后要核对当前绑定与数据来源。
- [原车消息监测](../../android/app/src/main/java/io/github/lkyauto/lynkco/notify/VehicleNoticeMonitor.kt)从可用车辆接口查询消息。[通知历史](../../android/app/src/main/java/io/github/lkyauto/lynkco/notify/VehicleNoticeHistory.kt)是本机已同步内容的记录，无法恢复上游已删除的消息。

[核对跨端兼容](Vehicle.md) · [查看验证方式](Verification.md) · [选择部署方案](Server.md)
