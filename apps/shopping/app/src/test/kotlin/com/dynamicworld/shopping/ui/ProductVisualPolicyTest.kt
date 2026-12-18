package com.dynamicworld.shopping.ui

import com.dynamicworld.shopping.R
import com.dynamicworld.shopping.database.Product
import org.junit.Assert.*
import org.junit.Test

class ProductVisualPolicyTest {
    private fun product(title: String, brand: String = "Example", description: String = "") = Product(
        sku = "new-unrelated-catalog-id", title = title, brand = brand, category = "Travel", seller = "Store",
        description = description, price_minor = 1900, stock_count = 3,
    )
    @Test fun `new catalog identity uses model attributes and conflicting variants stay unpictured`() {
        assertEquals(R.drawable.product_travelspark_65w_generated, ProductVisualPolicy.photo(product("TravelSpark 65W Charger", "TravelSpark")))
        assertNull(ProductVisualPolicy.photo(product("TravelSpark 65W Charger", "TravelSpark", "3-port with UK plug")))
        assertNull(ProductVisualPolicy.photo(product("TravelSpark 45W Charger", "TravelSpark", "USB-A port")))
        assertNull(ProductVisualPolicy.photo(product("TravelSpark 100W Charger", "TravelSpark")))
    }
    @Test fun `adapter and earbud categories cannot borrow contradictory photography`() {
        assertNull(ProductVisualPolicy.photo(product("Universal Travel Adapter", description = "USB-C charging")))
        assertNull(ProductVisualPolicy.photo(product("EU Travel Adapter", description = "Two USB-A ports")))
        assertNull(ProductVisualPolicy.photo(product("Wireless Earbuds", description = "Audio headphones")))
        assertEquals(R.drawable.product_audio_headphones_cc0, ProductVisualPolicy.photo(product("Over-ear Headphones")))
    }
    @Test fun `connector examples make no claim about the full cable`() {
        val cable = product("USB-C charging cable")
        assertEquals(R.drawable.product_usb_c_connector_cc0, ProductVisualPolicy.photo(cable))
        assertEquals("Connector example", ProductVisualPolicy.caption(cable))
        assertNull(ProductVisualPolicy.photo(product("USB-C to Lightning cable")))
    }
}
