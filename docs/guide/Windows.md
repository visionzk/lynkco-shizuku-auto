# Windows 本地运行

适用 [CloudCheck 2.0.1 · Windows x64](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/win-v2.0.1/CloudCheck-win-v2.0.1-win64.exe)。正式 EXE 已完成独立目录启动、重启和管理页面验证。原生窗口、系统托盘和开机自启未在这一版逐项实机复测。

## 选择启动方式

**日常桌面使用**　将 EXE 放在自己有写权限的独立文件夹。桌面窗口依赖 WebView2。托盘菜单提供管理后台入口和「复制管理员令牌」。关闭窗口可能只是最小化，停用时留意托盘的「退出轻云签」。

**本机浏览器方式**　在 EXE 所在文件夹打开 PowerShell。以下命令指定单独的数据目录和端口。首次测试请用新目录，不要指向正在使用的实例。

```powershell
.\CloudCheck-win-v2.0.1-win64.exe --check-runtime
.\CloudCheck-win-v2.0.1-win64.exe --headless --no-browser --data-dir "$PWD\cc-data" --port 18199
```

第一条检查运行依赖。第二条启动无窗口模式，没有托盘或自动弹出的浏览器。请先确认端口空闲。首次解包需要一点时间，随后手动访问下列地址。

| 地址 | 用途 |
| --- | --- |
| `http://127.0.0.1:18199/api/health` | 检查 `ok`、`db_ok` 与 `version` |
| `http://127.0.0.1:18199/admin` | 使用 `cc-data\.env.server` 中的管理员令牌 |
| `http://127.0.0.1:18199/` | 个人用户登录或注册 |

无窗口模式用于临时验证。结束前先确认没有任务或写入，核对端口和进程，只结束本次测试的进程树。强制结束可能丢失在途数据，日常运行优先用托盘正常退出。

![Windows 2.0.1 本地登录页](../assets/windows-signin.png)

## 旧版与重启

默认数据位置按指定目录、EXE 同级可写目录、本机应用数据目录的顺序选择。本例的 `cc-data` 与直接双击 EXE 的默认目录不同。重启要沿用相同目录。看到全新实例时先查路径，不要重新生成密钥。保留旧 EXE 及完整数据副本后再评估升级。1.x 到 2.0.1 的原地迁移尚未完整验证。

[管理与邀请码](Admin.md) · [网页端定时](Dashboard.md) · [手机联动限制](Vehicle.md)
