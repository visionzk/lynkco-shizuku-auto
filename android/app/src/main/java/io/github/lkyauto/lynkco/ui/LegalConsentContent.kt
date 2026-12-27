package io.github.lkyauto.lynkco.ui

import io.github.lkyauto.lynkco.state.AppConfig
import io.github.lkyauto.lynkco.state.CURRENT_LEGAL_CONSENT_VERSION
import io.github.lkyauto.lynkco.state.ExecutionMode

data class ConsentSection(
    val id: String,
    val title: String,
    val badge: String,
    val highlightWarning: Boolean = false,
    val bullets: List<String>
)

object LegalConsentContent {
    const val REPO_URL = "https://github.com/zimiaonei/lynkco-shizuku-auto"
    const val MANDATORY_READ_SECONDS: Int = 30
    const val CONSENT_CHECKBOX_LABEL =
        "我已完整阅读满 30 秒并充分理解上述风险提示、免责声明、用户协议与开源声明，自愿承担全部使用风险"

    val sections: List<ConsentSection> = listOf(
        ConsentSection(
            id = "risk",
            title = "一、风险提示",
            badge = "强制阅读 30s",
            highlightWarning = true,
            bullets = listOf(
                "单设备互斥登录风险：领克官方同一账号仅允许单设备在线。使用「直连协议模式」在本应用内登录后，会顶掉本机或其他设备上的领克官方 App 登录态（影响远程控车、蓝牙钥匙、数字钥匙）；反之在官方 App 重新登录也会导致本应用协议模式失效。主力控车机请优先选择「Shizuku 控屏模式」或「端云零顶号联动」。",
                "远程物理车控与人身财产安全风险：远程解锁车门、开启后备箱、车窗透气/全开、启动空调与启停充电均为真实物理车辆操作。误触、网络延迟或车辆处于雨雪/密闭车库/非安全停车区域时，可能造成财物失窃、车辆磕碰、雨雪进水、夹伤或电能耗尽；高危指令请务必开启生物识别确认并核实车辆周边安全。",
                "平台风控与接口变更风险：无论是直连协议请求、GRIC 车联查询还是 Shizuku 界面模拟点击，均可能因领克 App 版本升级、接口加密调整或风控策略收紧导致任务失败、积分未入账、车控不可用或活动资格受限。",
                "控屏与自动解锁风险（Shizuku 模式）：自动解锁 PIN 功能内置单次尝试硬限与跨日熔断保护，但若系统升级、密码变更未同步或界面改版，仍可能出现误点击或触发锁屏冷却，请先完整试跑验收后再开启无人值守定时。",
                "自部署云端与密钥保管风险：若启用「端云联动」连接自部署服务端或 Windows 桌面端，请确保宿主机安全、开启 HTTPS/可信组网并妥善保管管理员令牌、GRIC 密钥及导出的诊断包/迁移 JSON，切勿在公开网络或非信任设备泄露。"
            )
        ),
        ConsentSection(
            id = "disclaimer",
            title = "二、免责声明",
            badge = "责任边界",
            bullets = listOf(
                "本软件仅限个人学习、移动端自动化技术研究与自用设备日常效率体验，不得用于任何商业或盈利目的。",
                "本软件为社区个人开源项目，与领克（Lynk & Co）、吉利汽车、腾讯/微信、Shizuku 及任何相关方均无从属、合作、授权或官方背书关系。",
                "本软件按「现状（AS IS）」提供，不附带任何明示或暗示的稳定性、可用性或持续维护保证。因使用或无法使用本软件产生的任何账号异常、权益变动、车辆物理风险、锁屏、数据损失或法律纠纷，均由使用者自行承担，项目作者及贡献者不承担任何责任。"
            )
        ),
        ConsentSection(
            id = "user_agreement",
            title = "三、用户协议",
            badge = "使用规范",
            bullets = listOf(
                "严禁将本软件用于收费代签牟利、批量控号、恶意高频请求或任何违反所在地法律法规及平台服务条款的行为。",
                "隐私与加密说明：本软件官方不设中心化云端服务器，不收集或上传您的个人凭据。单机模式下全部敏感密钥、Token、锁屏 PIN 与邮箱授权码均通过 Android Keystore AES-256-GCM 加密保存在应用私有目录；端云联动模式下数据仅在您的手机与您自主部署的服务端/Windows 端之间传输（您主动配置的第三方推送渠道除外），随时可一键清除或解绑。",
                "请妥善保管本地设备安全与导出的诊断包/迁移 JSON，切勿将个人真实凭据提交至公开仓库或分享给他人。"
            )
        ),
        ConsentSection(
            id = "open_source",
            title = "四、开源声明",
            badge = "开源合规",
            bullets = listOf(
                "本项目为免费开源社区项目，源代码公开托管于 GitHub（$REPO_URL），欢迎审阅源码与提交改进，严禁倒卖安装包或闭源收费分发。",
                "如相关权利人认为本项目存在侵犯合法权益的情形，请通过 GitHub Issue 联系，维护者核实后将第一时间配合修改或下架处理。",
                "核心开源组件致谢：Kotlin / AndroidX / Jetpack Compose / OkHttp（Apache License 2.0）、Shizuku API（Apache License 2.0）、Google ML Kit Chinese Text Recognition（Google APIs Terms of Service）。"
            )
        )
    )

    fun canSkipOnboardingAtStep(step: Int): Boolean = step >= 2

    fun canProceedLegalConsent(checked: Boolean, remainingSeconds: Int = 0): Boolean =
        checked && remainingSeconds <= 0

    fun needsUpgradeLegalGate(config: AppConfig): Boolean =
        config.onboardingCompleted && config.legalConsentVersion < CURRENT_LEGAL_CONSENT_VERSION

    fun needsOnboarding(config: AppConfig, override: Boolean): Boolean =
        !config.onboardingCompleted || override

    fun resolveVisibleTabOnModeSwitch(currentTab: Int, mode: ExecutionMode): Int {
        return if (mode == ExecutionMode.PROTOCOL_API && currentTab == 2) 0 else currentTab
    }
}
