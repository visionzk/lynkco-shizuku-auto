# Python 离线预演

这条路线用来检查依赖、配置缺项和任务入口。已在 Windows、Python 3.14 的干净目录验证。只需项目源码和依赖，离线预演不要求填写真实登录资料。

## 准备环境

在仓库根目录打开 PowerShell，使用独立虚拟环境。首次安装依赖需要网络。

```powershell
python3.14 -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r requirements.txt
```

若已安装的 Python 3.14 命令名是 `python`，先用 `python --version` 核对解释器。已有虚拟环境的用户可复用对应解释器。

## 运行三项检查

```powershell
.\.venv\Scripts\python.exe -m src.lynkco.daily_tasks --dry-run
.\.venv\Scripts\python.exe -m src.lynkco.coupon --dry-run
.\.venv\Scripts\python.exe -m src.lynkco.vehicle --dry-run
```

| 入口 | 输出中的 mode | 用来检查 |
| --- | --- | --- |
| daily_tasks | `dry_run` | 签到、分享、通知与配置项 |
| coupon | `aftersale_coupon_dry_run` | 售后券任务配置 |
| vehicle | `vehicle_snapshot_dry_run` | 车辆查询所需配置 |

三次结果都有 `networkCalls: 0`。空配置的每日任务返回 `readyForLiveRun: false`，表示还缺运行条件。查看 `missingRequired` 即可定位缺项。

## 正式运行前

保留 `--dry-run` 直到确认账号、分享与推送设置。去掉参数可能触发真实操作。不要提交 `.env`、运行目录或完整预演输出。

**Termux 与控屏工具**　[Termux 脚本](../../scripts/termux)使用独立依赖。Android 上的 ADB、应用后台权限和定时环境没有按本页命令复验。`src.ui_auto.runner` 的界面预览需要连接设备，不能用上面的零网络结果替代。

[回到选型](Home.md) · [技术路线](Architecture.md)
