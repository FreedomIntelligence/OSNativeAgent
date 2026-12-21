package org.osnative.agent.gui

internal object SensitiveInputPolicy {
    private val sensitive = Regex(
        "(?i)(password|passwd|密码|验证码|otp|one.?time|card.?number|银行卡|身份证|id.?number|cvv|安全码)",
    )

    fun matches(text: String, description: String, resourceId: String, password: Boolean): Boolean =
        password || sensitive.containsMatchIn(listOf(text, description, resourceId.substringAfterLast('/')).joinToString(" "))
}
