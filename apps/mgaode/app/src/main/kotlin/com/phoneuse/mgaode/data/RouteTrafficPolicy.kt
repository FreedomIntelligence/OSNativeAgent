package com.phoneuse.mgaode.data

object RouteTrafficPolicy {
    const val SMOOTH = "smooth"
    const val SLOW = "slow"
    const val CONGESTED = "congested"

    private val modes = setOf("driving", "transit", "taxi", "walking", "cycling")

    /** A route update targets the primary option of one mode, as shown in the UI. */
    fun effectiveOptions(
        options: List<RouteOption>, mode: String, etaMinutes: Int,
        trafficLevel: String, incident: String?,
    ): List<RouteOption> {
        require(etaMinutes in 1..1440)
        val targetMode = requireNotNull(normalizeMode(mode))
        var applied = false
        return options.map { option ->
            if (!applied && normalizeMode(option.mode) == targetMode) {
                applied = true
                option.copy(duration = "${etaMinutes}分钟", description = incident ?: trafficText(trafficLevel))
            } else option
        }
    }

    fun normalizeMode(raw: String): String? = when (raw.trim().lowercase()) {
        "driving", "drive", "驾车" -> "driving"
        "transit", "公共交通", "公交" -> "transit"
        "taxi", "打车" -> "taxi"
        "walking", "walk", "步行" -> "walking"
        "cycling", "cycle", "骑行" -> "cycling"
        else -> null
    }?.takeIf { it in modes }

    fun normalizeTrafficLevel(raw: String): String? = when (raw.trim().lowercase()) {
        SMOOTH, "畅通" -> SMOOTH
        SLOW, "缓行" -> SLOW
        CONGESTED, "拥堵" -> CONGESTED
        else -> null
    }

    fun trafficText(level: String): String = when (normalizeTrafficLevel(level)) {
        SMOOTH -> "路况畅通"
        SLOW -> "部分路段缓行"
        CONGESTED -> "前方拥堵"
        else -> "路况未知"
    }

    fun parseDurationMinutes(raw: String): Int? {
        val value = raw.trim()
        Regex("^(\\d+)分钟$").matchEntire(value)?.let {
            return it.groupValues[1].toInt()
        }
        Regex("^(\\d+)小时(?:(\\d+)分)?$").matchEntire(value)?.let {
            val hours = it.groupValues[1].toInt()
            val minutes = it.groupValues[2].takeIf(String::isNotEmpty)?.toInt() ?: 0
            return hours * 60 + minutes
        }
        return null
    }
}
