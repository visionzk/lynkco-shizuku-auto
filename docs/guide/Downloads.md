# 下载文件与校验

核验日期为 2026-12-29。以下各端分别发布。需要复现某个版本时优先使用带标签的 GitHub Release。镜像内容可能随更新变化，请比对文件校验值。

| 平台 | GitHub 正式包 | 国内镜像 | 字节数 |
| --- | --- | --- | ---: |
| Android 2.0.11 | [arm64 APK](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/v2.0.11/lynkco-shizuku-auto-v2.0.11-arm64.apk) | [CNB](https://cnb.cool/zimiaonei/lynkco-shizuku-auto/-/releases/download/v2.0.11/lynkco-shizuku-auto-v2.0.11-arm64.apk) | 20,461,206 |
| iOS 1.0.0 | [Scriptable JS](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-scriptable.js) | [CNB 固定提交](https://cnb.cool/zimiaonei/lynkco-shizuku-auto/-/git/raw/fb0a76dcc70e7d2a5a0323922eb28a244a710bd3/ios/dist/lynkco-scriptable.js) | 198,593 |
| Windows 2.0.1 | [x64 EXE](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/win-v2.0.1/CloudCheck-win-v2.0.1-win64.exe) | [CNB](https://cnb.cool/zimiaonei/lynkco-shizuku-auto/-/releases/download/win-v2.0.1/CloudCheck-win-v2.0.1-win64.exe) | 33,487,334 |
| Server 2.0.5 | [更新包](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/server-v2.0.5/cloudcheck-server-server-v2.0.5.tar.gz) | [CNB](https://cnb.cool/zimiaonei/lynkco-shizuku-auto/-/releases/download/server-v2.0.5/cloudcheck-server-server-v2.0.5.tar.gz) | 504,658 |

## 在电脑上核对文件

Windows PowerShell 在下载目录执行以下命令。校验其他文件时替换文件名。比较完整的 64 位十六进制结果，大小写不影响匹配。

```powershell
Get-FileHash -Algorithm SHA256 -LiteralPath .\lynkco-scriptable.js
```

| 对象 | SHA-256 |
| --- | --- |
| Android APK | `4ce7d22438de04368feb569e17c3951383701e552b425acc81d318ffe24314e6` |
| Scriptable JS | `0441a878e1d87fa8b178bae7e627649a9d9bac0c576b4526a1fa76ee765f4366` |
| Windows EXE | `fb43e2175a4dffa857d6d333e7e9a2402c6017dff962cc48b7ca6b9e5a2929bc` |
| Server 更新包 | `8d71cffa1a0378be8abd22c372ed46a2459e6029598ec1f9c34046ab95d7bf14` |

## 如果不同

- 比对原始下载文件。编辑器改变换行也会改变脚本校验值。文件与目标版本不匹配时不要运行。
- 首次安装服务器请看[镜像部署](Server.md)或[源码构建](Source.md)。表中 `tar.gz` 是应用更新包，不包含全套部署模板。
- 发行历史、其他脚本与附件见[全部版本](https://github.com/zimiaonei/lynkco-shizuku-auto/releases)。老版本迁移前先看[已知差异](Verification.md)。
