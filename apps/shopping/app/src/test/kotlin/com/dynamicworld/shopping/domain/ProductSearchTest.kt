package com.dynamicworld.shopping.domain

import com.dynamicworld.shopping.database.Product
import org.junit.Assert.*
import org.junit.Test

class ProductSearchTest {
    private val product = Product(sku = "probe", title = "Pocket Charger", brand = "North", category = "Electronics",
        seller = "Official Store", description = "USB-C 65W with folding plug", price_minor = 4000,
        stock_count = 2, variant_label = "Navy")

    @Test fun matchesTermsAcrossFieldsAndIgnoresCaseAndWhitespace() {
        assertTrue(product.matchesSearch("  OFFICIAL   65w  navy "))
    }
    @Test fun unrelatedQueryDoesNotReturnFallback() {
        assertFalse(product.matchesSearch("nonexistent bicycle"))
        assertFalse(product.matchesSearch("65w bicycle"))
    }
    @Test fun updatedRecordImmediatelyChangesSearch() {
        assertTrue(product.matchesSearch("65w"))
        val updated = product.copy(description = "USB-C 45W with folding plug")
        assertFalse(updated.matchesSearch("65w"))
        assertTrue(updated.matchesSearch("45w"))
    }
    @Test fun emptyQueryAndUnavailableProductsRemainDiscoverable() {
        assertTrue(product.matchesSearch("  "))
        assertTrue(product.copy(available = false, stock_count = 0).matchesSearch("charger"))
    }

    private val cable = product.copy(title = "USB-C to USB-C 100W cable 2m", description = "")

    @Test fun bilingualAliasesAndUnitsMatchCurrentFields() {
        assertTrue(cable.matchesSearch("USB C to Type-C 100 W 2 米 数据线"))
        assertTrue(cable.matchesSearch("USB-C对USB-C 100瓦 2.0meters 線纜"))
        assertTrue(cable.matchesSearch("ＵＳＢ－Ｃ １００Ｗ ２ｍ cable"))
        assertTrue(product.matchesSearch("65瓦 USB C 充电器"))
        assertTrue(cable.copy(title = "USB-C对USB-C 100瓦 2米数据线").matchesSearch("100W cable 2m"))
    }

    @Test fun connectorPowerAndLengthAreNotWeakened() {
        assertFalse(cable.copy(title = "USB-A to USB-C 100W cable 2m").matchesSearch("USB-C to USB-C cable"))
        assertFalse(cable.copy(title = "USB-C to USB-C 100W cable 12m").matchesSearch("2m cable"))
        assertFalse(product.copy(description = "USB-C 165W").matchesSearch("65W"))
        assertFalse(cable.matchesSearch("USB-A cable"))
        assertFalse(cable.matchesSearch("100W cable 1m"))
    }

    @Test fun protocolsAndMaterialsRequireExplicitProductEvidence() {
        assertFalse(product.matchesSearch("PD charger"))
        assertFalse(product.matchesSearch("GaN charger"))
        assertTrue(product.copy(description = "USB-C Power Delivery 65W GaN").matchesSearch("PD 氮化镓 充电器"))
        assertFalse(product.matchesSearch("unknown-brand"))
    }

    @Test fun changingTranslatedDescriptionRemovesOldMatch() {
        assertTrue(cable.matchesSearch("2米 数据线"))
        assertFalse(cable.copy(title = "USB-C to USB-C 100W cable 1m").matchesSearch("2米 数据线"))
    }

    @Test fun descriptivePartialMatchesAreRankedBelowFullMatches() {
        val travel = product.copy(sku = "travel", title = "Travel charger")
        assertTrue(product.matchesSearch("travel 65W charger"))
        assertFalse(product.matchesAllSearchTerms("travel 65W charger"))
        assertTrue(travel.matchesAllSearchTerms("travel 65W charger"))
        assertEquals("travel", listOf(product, travel).sortedWith(productSearchOrder("travel 65W charger")).first().sku)
        assertFalse(cable.matchesSearch("travel 65W charger"))
    }
}
