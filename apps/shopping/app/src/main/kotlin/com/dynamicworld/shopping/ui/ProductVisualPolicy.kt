package com.dynamicworld.shopping.ui

import androidx.annotation.DrawableRes
import com.dynamicworld.shopping.R
import com.dynamicworld.shopping.database.Product

/** Optional, bundled illustrative photography. Identity, price and specifications
 * always come from Product; a category or an SKU is never evidence for a photo. */
internal object ProductVisualPolicy {
    @DrawableRes
    fun photo(product: Product): Int? {
        val title = product.title.lowercase()
        val text = "${product.title} ${product.category} ${product.description} ${product.variant_label} ${product.option_values}".lowercase()
        val brand = product.brand.lowercase()
        val watts = Regex("\\b(\\d{2,3})\\s*w(?:att)?s?\\b").find(title)?.groupValues?.get(1)?.toIntOrNull()
        val charger = "charger" in title && "cable" !in title && "power bank" !in title
        // Existing studio assets depict US-prong, single/dual-USB-C fictional
        // models. Explicitly conflicting connector/port variants must fall back.
        val incompatible = listOf("usb-a", "three port", "3-port", "triple", "uk plug", "eu plug", "type g", "type c plug").any(text::contains)
        return when {
            charger && !incompatible && brand == "travelspark" && watts == 45 -> R.drawable.product_travelspark_45w_generated
            charger && !incompatible && brand == "travelspark" && watts == 65 -> R.drawable.product_travelspark_65w_generated
            charger && !incompatible && brand == "tripcharge" && watts == 65 -> R.drawable.product_tripcharge_65w_generated
            charger && !incompatible && brand == "premiumplug" && watts == 65 -> R.drawable.product_premiumplug_65w_generated
            "packing cubes" in title && brand == "roamready" && ("4" in text || "four" in text) -> R.drawable.product_roamready_packing_cubes_generated
            "cable" in title && ("usb-c" in title || "type-c" in title) &&
                listOf("lightning", "hdmi", "micro-usb").none(text::contains) -> R.drawable.product_usb_c_connector_cc0
            // A fixed UK/US-to-EU adapter is not a universal or USB adapter.
            "adapter" in text -> null
            "headphone" in title && listOf("earbud", "in-ear", "in ear").none(text::contains) -> R.drawable.product_audio_headphones_cc0
            listOf("suitcase", "carry-on", "carry on", "luggage").any(title::contains) -> R.drawable.product_luggage_cc0
            listOf("backpack", "daypack", "travel pack").any(title::contains) -> R.drawable.product_travel_backpack_cc0
            else -> null
        }
    }

    fun caption(product: Product): String = when (photo(product)) {
        null -> "Photo unavailable"
        R.drawable.product_usb_c_connector_cc0 -> "Connector example"
        else -> "Illustrative photo"
    }
}
