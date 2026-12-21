package com.dynamicworld.shopping.domain

/** Acceptance is independent of whether a valid command changes any state. */
data class CartMutationResult(val accepted: Boolean, val changed: Boolean, val quantity: Int = 0, val code: String? = null) {
    companion object {
        fun rejected(code: String) = CartMutationResult(false, false, code = code)
    }
}

internal fun checkedShoppingInteger(value: Long, minimum: Int, maximum: Int): Int {
    require(value in minimum.toLong()..maximum.toLong()) { "integer_out_of_range" }
    return value.toInt()
}

internal fun cartQuantityDecision(existing: Int?, requested: Int, stock: Int, available: Boolean, add: Boolean): CartMutationResult {
    if (requested < 0 || (add && requested == 0)) return CartMutationResult.rejected("invalid_quantity")
    val quantity = if (add) (existing ?: 0).toLong() + requested.toLong() else requested.toLong()
    if (quantity > Int.MAX_VALUE) return CartMutationResult.rejected("invalid_quantity")
    if (quantity > 0 && (!available || quantity > stock)) return CartMutationResult.rejected("insufficient_stock")
    if (!add && existing == null && quantity > 0) return CartMutationResult.rejected("cart_item_not_found")
    return CartMutationResult(true, (existing ?: 0).toLong() != quantity, quantity.toInt())
}
