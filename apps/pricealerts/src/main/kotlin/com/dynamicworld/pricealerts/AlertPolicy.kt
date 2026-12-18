package com.dynamicworld.pricealerts

data class OfferSnapshot(val priceMinor: Long?, val available: Boolean, val detail: String = "")

object AlertPolicy {
    val modes = setOf("any_change", "below_price", "at_or_below_price")
    fun matches(mode: String, maximum: Long?, value: OfferSnapshot): Boolean =
        value.available && value.priceMinor != null && maximum != null &&
            if (mode == "below_price") value.priceMinor < maximum else value.priceMinor <= maximum

    fun shouldNotify(mode: String, maximum: Long?, before: OfferSnapshot?, after: OfferSnapshot): Boolean {
        require(mode in modes)
        require(mode == "any_change" || (maximum != null && maximum > 0))
        if (before == after) return false
        if (mode == "any_change") return before != null
        return matches(mode, maximum, after) &&
            (before == null || !matches(mode, maximum, before) || before.priceMinor != after.priceMinor)
    }
}
