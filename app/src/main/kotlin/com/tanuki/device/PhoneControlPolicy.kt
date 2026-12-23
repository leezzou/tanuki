package com.tanuki.device

import java.text.Normalizer

/** 只允许用户选中的单个前台应用；敏感标记缺失时仍必须逐次由用户确认。 */
internal object PhoneControlPolicy {
    const val GRANT_MS = 5 * 60_000L
    const val MAX_NODES = 256
    const val SCREEN_MS = 45_000L

    private val restricted = Regex(
        "bank|wallet|pay|financ|authenticat|systemui|permissioncontroller|packageinstaller|settings|keychain|" +
            "password|credential|keyguard|securitycenter|accessibility|launcher|inputmethod|messaging|contacts|" +
            "支付宝|微信|银行|密码|支付|钱包|验证码|登录|安全中心|设置|短信|通讯录|com\\.tencent\\.mm",
        RegexOption.IGNORE_CASE
    )
    private val sensitive = Regex(
        "支付|收款|付款|下单|汇款|转账|购买|收银|充值|确认订单|订阅|提现|银行卡|验证码|口令|密钥|密码|解锁|登录|登陆|账号|帐号|身份验证|授权|人脸|指纹|签名|助记词|" +
            "sign[ _-]?in|log[ _-]?in|pass[ _-]?(word|code)|pin[ _-]?code|verification|credential|one.time|two.factor|oauth|authenticat|\\botp\\b|\\b2fa\\b|token|secret|security code|payment|checkout|credit.card|transfer funds|confirm order|buy now|purchase",
        RegexOption.IGNORE_CASE
    )
    private val danger = Regex(
        "删除|移除|发送|发布|允许|同意|安装|卸载|清空|提交|分享|确认|转发|拨打|备份|恢复|清除|注销|重置|下载|开启权限|" +
            "delete|remove|send|publish|allow|agree|install|submit|share|confirm|forward|reset|download",
        RegexOption.IGNORE_CASE
    )

    private fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .replace(Regex("[\\p{Cf}\\p{Z}\\s]+"), "")

    fun targetAllowed(pkg: String, label: String, ownPackage: String): Boolean =
        pkg != ownPackage && pkg != "android" && pkg.matches(Regex("[A-Za-z0-9_.]+")) &&
            label.isNotBlank() && !restricted.containsMatchIn(normalized("$pkg $label"))

    fun allowedPage(text: String): Boolean =
        !sensitive.containsMatchIn(text) && !sensitive.containsMatchIn(normalized(text))

    fun clickable(text: String): Boolean = text.isNotBlank() && text.length <= 96 &&
        text.none { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' } &&
        allowedPage(text) && !danger.containsMatchIn(normalized(text))

    fun active(start: Long, now: Long, unlocked: Boolean, foreground: String?, selected: String) =
        unlocked && foreground == selected && now - start in 0 until GRANT_MS

    /** 只接受节点引用，不接受坐标、系统操作、任意 Intent 或 Shell。 */
    fun parse(line: String): String? {
        if (line == "screen") return null
        require(line.matches(Regex("click [a-f0-9]{16}"))) { "invalid_request" }
        return line.substringAfter(' ')
    }
}
