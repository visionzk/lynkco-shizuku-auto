<p align="center"><img src="server/static/favicon.svg" width="64" alt="轻云签"></p>

# 领克自动签到 · 轻云签

领克车主的个人自动化工具。用手机完成每日签到和文章分享，或让常开的电脑、自建服务器负责定时任务。车况与原车通知按需使用。

**[使用手册（Wiki）](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki)　·　[服务器部署](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki/Server)　·　[版本与校验](docs/guide/Downloads.md)　·　[常见问题](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki/Troubleshooting)**

> [!IMPORTANT]
> **轻云签是非官方开源项目，仅供个人学习与技术交流。** 不制作、修改或传播厂家 App 文件。测试仅限作者本车与有限环境。
>
> 直连登录可能与官方 App 互踢，影响蓝牙钥匙、NFC 数字钥匙和应急控车。使用本项目还可能触发平台风控、造成电瓶亏电或车控误操作，引发人身伤害、财产损失及质保、保险理赔争议。
>
> **如有任何顾虑，请勿下载或使用。已安装或部署的，请立即停用、卸载并清除本地与服务端全部配置和凭据。** 使用前请完整阅读[免责声明与安全须知](#免责声明与安全须知)与[完整使用须知与法律声明](docs/TERMS.md)。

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

## 免责声明与安全须知

> [!WARNING]
> **如对账号、数字钥匙、电池寿命、车辆安全、隐私、质保或保险理赔有任何顾虑，请勿下载或使用。已安装或部署的，请立即按以下步骤停用并卸载。**
>
> 1. 先分别关闭手机、电脑和服务端的定时任务及预约出行计划，确认没有待执行的车控指令。仅卸载手机应用无法停止服务器任务。
> 2. 解除设备绑定，停止运行并彻底卸载或移除相关客户端、脚本与服务端容器。清除全部本地与服务端配置及凭据，包括数据卷、导出文件和备份中的副本。
> 3. 仅使用厂家官方 App，重新核对登录状态、钥匙和车辆实际状态。

### 使用范围与授权

本项目仅供个人学习、自动化与车联网技术研究及开源技术交流。**严禁商用、收费代签或代管、SaaS 托管、倒卖、闭源分发及批量控号。** 遵守平台服务条款，按需低频访问。严禁高频轮询、接口压测、规避限流、非法获取或利用平台数据及干扰服务正常运行，相关行为可能引发违约及《反不正当竞争法》争议。

仅可使用本人合法持有的自用账号，且车辆必须归本人合法所有或已获车主明确的单独书面授权。不得超出授权范围、期限或平台权限。**严禁越权访问、定位、监控或控制他人车辆，严禁绕过或弱化鉴权、二次确认、限流等安全门禁。** 非法获取系统数据、控制或破坏车机、T-Box 或平台系统，以及非法获取、提供或出售个人信息，可能触犯《刑法》第 285 条、第 286 条及第 253 条之一。

### 品牌与厂家文件

轻云签是社区独立研究项目。「领克 / Lynk & Co」「吉利 / Geely」「腾讯 / 微信」等名称仅在说明兼容性所必需的范围内作指示性合理使用（Nominative Fair Use）。项目不使用厂家官方图形 Logo 作为自身标识，与相关方无隶属、合作、赞助、授权或背书关系。商标及其他知识产权归各自权利人所有。

本仓库不存放、制作、修改或传播厂家官方 App 安装包（APK/IPA）、破解或修改版客户端、车机固件或受版权保护的官方资源，也不分发这些文件的反编译产物。项目不在源码中硬编码厂家私有通信签名密钥，也不随构建产物分发此类密钥。工具不对官方 App 本体、车机系统、车辆硬件或总线实施篡改、注入、改装或刷写。

### 测试范围与用车风险

测试仅限作者本人自有车辆、少量个人设备及离线模拟环境，无法覆盖全部车型、年款、动力形式、车机版本、手机系统及新版官方 App。详见[验证范围与已知限制](docs/guide/Verification.md)。**Android 2.0.12 本机直连的[远程启动发动机与熄火](docs/guide/Vehicle.md)仅通过离线模拟，尚未在燃油或混动实车上验证。**

- **登录与钥匙。** 单设备互斥登录可能导致 Android 直连、iOS 脚本、Windows 或自建服务与官方 App 相互顶下线，蓝牙钥匙、NFC 数字钥匙、应急控车或官方通知可能失效。
- **控屏与风控。** Shizuku / ADB 控屏可能误点击、误发消息或因解锁失败触发锁屏冷却。平台风控或接口变更随时可能导致功能失效、积分未到账或账号受限。出现异常立即停用并回到官方 App 核查。
- **电量与磨损。** 刷新车况或控车可能唤醒 T-Box。反复唤醒或长时间运行空调、加热等设备，可能造成 12V 蓄电池或动力电池亏电，加速部件损耗。
- **延迟与误操作。** 多跳网络可能延迟，状态快照并非实时。即使显示超时，车门、车窗等也可能已动作。请先到现场确认，切勿连续重发，以免夹伤人员或造成财物失窃。
- **禁止控车的场景。** 行驶中、未安全驻车、车内或车旁有人或宠物、处于车库、密闭空间或其他危险环境，以及送修、代驾、出借、长期停放或电量不足时，严禁远程控车，须提前停用相关定时计划。**严禁在车库或密闭空间启动发动机，尾气可致一氧化碳中毒。**

### 质保、三包与商业保险

使用非官方工具可能违反购车合同或车联网服务条款，引发整车、三电或车机拒保、脱保及三包争议，也可能引发商业保险拒赔、减赔争议。第三者造成保险事故的，保险人赔付后可能在赔付范围内依法向责任第三者代位追偿。是否承担责任取决于适用法律、合同、损害原因及证据，使用工具本身不当然导致脱保或拒赔。

### 汽车数据与个人信息

作者不运营面向公众的云端后台，不通过本项目收集、中转或存储用户的账号凭据、VIN、GPS 轨迹、哨兵影像或控车日志，也无权访问用户实例中的这些数据。作者仅发布代码、未参与实例数据处理且未决定处理目的和方式时，不因发布代码而成为该实例的汽车数据处理者或个人信息处理者。主体身份以实际处理活动为准。

联网功能会与上游平台、所绑定的自部署实例或自行配置的推送服务通信。使用者与自部署运维者须就各自控制的处理活动独立履行《汽车数据安全管理若干规定（试行）》《个人信息保护法》《数据安全法》《网络安全法》规定的适用义务。将处理范围限制在必要限度内，依法告知并取得必要同意，对行踪轨迹、可识别个人的影像等敏感个人信息依法取得单独同意，落实访问控制、安全存储及到期删除。车主授权不能代替其他相关人员依法应给出的同意。

### 第三方版本与评估副本

本项目提供技术中立的研究工具。第三方独立 Fork、修改、重新打包、镜像分发、代管站点或植入恶意代码均由相应第三方自行负责，与未参与这些行为的原作者及维护者无关。仅作代码或技术评估、非自用测试时，请使用离线模拟环境。**评估或测试结束后 24 小时内须彻底删除全部副本与构建产物，严禁超期留存或二次传播。**

### 风险承担与责任限制

- **按现状提供（AS-IS / NO WARRANTY）。** 在法律允许范围内，不作安全性、准确性、兼容性、持续可用性或特定用途适用性的明示或默示担保。使用者须自行评估并自愿承担使用、误用或无法使用的风险。
- **自甘风险与责任上限。** 在适用法律允许且约定有效的范围内，作者、维护者和贡献者就免费开源版本承担的累计赔偿责任上限为 **人民币 0 元**。该上限不适用于法律禁止免责或限责的情形，包括造成对方人身损害或因故意、重大过失造成对方财产损失的责任。
- **不可抗力。** 因不可抗力无法履行义务的，按其实际影响依法部分或全部免责，并应及时通知、提供证明和采取减损措施。平台变更或网络故障不当然构成不可抗力。

### 权利通知与条款效力

权利人可通过 [GitHub Issues](https://github.com/zimiaonei/lynkco-shizuku-auto/issues) 提交具体文件或模块链接、权利依据及诉求，勿公开敏感资料。维护者在收到有效权利证明与说明后，将尽快启动核查（通常于 **3 个工作日内** 首次响应），核实后及时修改、移除相关模块或下架。正式版权投诉请遵循 [GitHub DMCA 通知删除流程](https://docs.github.com/en/site-policy/content-removal-policies/guide-to-submitting-a-dmca-takedown-notice)。通知删除（Notice & Takedown）机制不当然产生避风港保护。

条款可分割，个别条款无效或不可执行不影响其余可独立执行的条款。未行使或迟延行使权利不构成弃权。本声明不构成法律意见。

**下载、克隆、编译、部署或使用本项目，即视为您已完整阅读、理解并同意本声明及[完整使用须知与法律声明](docs/TERMS.md)中的全部条款。不同意请勿继续。** 依法须另行提示、说明或取得同意的，仍应履行相应程序。

<details>
<summary>支持与致谢</summary>

完整条款、远程车控专项协议及开源组件致谢见[使用须知与项目声明](docs/TERMS.md)。本项目永久免费开源，如愿支持维护，可点 Star 或查看[自愿赞赏](docs/assets/sponsor-qr.jpg)。

</details>
