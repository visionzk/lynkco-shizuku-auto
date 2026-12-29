# 领克自动签到 · iPhone

[iPhone 使用手册（Wiki）](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki/iPhone) · [快捷指令图解与旧版迁移](https://github.com/zimiaonei/lynkco-shizuku-auto/wiki/Shortcuts) · [其他客户端](../docs/guide/Modules.md) · [文件校验](../docs/guide/Downloads.md)

下载 [Scriptable 正式版 1.0.0](https://github.com/zimiaonei/lynkco-shizuku-auto/releases/download/ios-v1.0.0/lynkco-scriptable.js)，在 Scriptable 里保存为「领克自动签到」。直连登录可能影响官方 App 登录状态。

快捷指令采用已实测的 **Run Script → Input Type 选 None**，关闭「运行前确认」「Allow Long Running」「运行时显示」「运行时打开」。时间可以自选。旧脚本内置说明可能仍要求填写 `auto`，详见[版本差异](../docs/guide/Shortcuts.md)。

<img src="../docs/assets/ios-shortcut.jpg" width="300" alt="每天 06:30 的快捷指令配置示例">

仓库内也可直接阅读[安装与首次检查](../docs/guide/iPhone.md)和[快捷指令图解](../docs/guide/Shortcuts.md)。

开发者可在仓库根目录运行 `node ios/scripts/build.mjs --check`，核对分发脚本和模块。测试环境见[核验记录](../docs/guide/Verification.md)。
