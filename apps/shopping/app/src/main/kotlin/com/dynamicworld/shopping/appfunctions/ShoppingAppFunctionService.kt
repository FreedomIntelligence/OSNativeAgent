package com.dynamicworld.shopping.appfunctions

import android.app.appfunctions.AppFunctionException
import android.app.appfunctions.AppFunctionService
import android.app.appfunctions.ExecuteAppFunctionRequest
import android.app.appfunctions.ExecuteAppFunctionResponse
import android.app.appsearch.GenericDocument
import android.content.pm.SigningInfo
import android.os.CancellationSignal
import android.os.OutcomeReceiver
import com.dynamicworld.shopping.database.ShoppingDatabase
import com.dynamicworld.shopping.domain.ShoppingDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** API 37 AppFunctions transport over Shopping's single canonical domain service. */
class ShoppingAppFunctionService : AppFunctionService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onExecuteFunction(
        request: ExecuteAppFunctionRequest,
        callingPackage: String,
        callingPackageSigningInfo: SigningInfo,
        cancellationSignal: CancellationSignal,
        callback: OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException>,
    ) {
        if (cancellationSignal.isCanceled) {
            callback.onError(error(AppFunctionException.ERROR_CANCELLED, "cancelled before dispatch"))
            return
        }
        scope.launch {
            try {
                if (request.functionIdentifier in com.dynamicworld.pricealerts.PriceAlerts.functions) {
                    val result = com.dynamicworld.shopping.domain.shoppingPriceAlerts(applicationContext).execute(request.functionIdentifier, request.parameters)
                    callback.onResult(ExecuteAppFunctionResponse(GenericDocument.Builder<GenericDocument.Builder<*>>("price.alerts", "result", "price.alerts.v1").setPropertyString("result_json", result.toString()).build()))
                    return@launch
                }
                val parameters = request.parameters
                val value = when (request.functionIdentifier) {
                    SEARCH -> search(parameters)
                    CART_GET -> domain().cart()
                    CART_ADD -> mutate(request, cancellationSignal, add = true)
                    CART_SET -> mutate(request, cancellationSignal, add = false)
                    CHECKOUT_PREVIEW -> domain().checkoutPreview()
                    ORDER_STATUS -> domain().orderStatus(parameters.requiredString("order_id", 200))
                    REFUND_PREVIEW -> domain().refundPreview(
                        parameters.requiredString("order_id", 200),
                        parameters.requiredString("reason", 500),
                    )
                    GET_OPERATION -> operation(parameters.requiredString("operation_id", 100))
                    else -> throw FunctionError(AppFunctionException.ERROR_FUNCTION_NOT_FOUND, "unknown function")
                }
                callback.onResult(ExecuteAppFunctionResponse(document(value, "osnative.shopping.result.v1")))
            } catch (failure: FunctionError) {
                callback.onError(error(failure.code, failure.message.orEmpty()))
            } catch (failure: IllegalArgumentException) {
                callback.onError(error(AppFunctionException.ERROR_INVALID_ARGUMENT, failure.message.orEmpty()))
            } catch (failure: Exception) {
                callback.onError(error(AppFunctionException.ERROR_APP_UNKNOWN_ERROR, failure.message ?: "provider failure"))
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun search(parameters: GenericDocument): JSONObject {
        val maximum = parameters.optionalLong("maximum_price_minor")
        require(maximum == null || maximum >= 0) { "maximum_price_minor is invalid" }
        val limit = com.dynamicworld.shopping.domain.checkedShoppingInteger(parameters.optionalLong("limit") ?: 20L, 1, 50)
        require(limit in 1..50) { "limit is out of range" }
        return domain().search(
            query = parameters.optionalString("query", 300),
            category = parameters.optionalString("category", 120),
            maximumPriceMinor = maximum,
            availableOnly = parameters.optionalBoolean("available_only") ?: true,
            limit = limit,
        )
    }

    private suspend fun mutate(
        request: ExecuteAppFunctionRequest,
        cancellation: CancellationSignal,
        add: Boolean,
    ): JSONObject {
        val actionId = request.extras.getString(EXTRA_ACTION_ID)
            ?.takeIf(ACTION_ID::matches)
            ?: throw FunctionError(AppFunctionException.ERROR_INVALID_ARGUMENT, "missing OS-native action id")
        if (cancellation.isCanceled) throw FunctionError(AppFunctionException.ERROR_CANCELLED, "cancelled before mutation")
        val sku = request.parameters.requiredString("sku", 160)
        val quantity = com.dynamicworld.shopping.domain.checkedShoppingInteger(request.parameters.requiredLong("quantity"), if (add) 1 else 0, 99)
        require(quantity in (if (add) 1 else 0)..99) { "quantity is out of range" }
        return if (add) {
            domain().addToCart(sku, quantity, actionId, "android_appfunctions")
        } else {
            domain().setCartQuantity(sku, quantity, actionId, "android_appfunctions")
        }
    }

    private suspend fun operation(operationId: String): JSONObject {
        require(operationId.matches(ACTION_ID)) { "operation_id is malformed" }
        val value = domain().operation(operationId)
        return JSONObject().put("operation_id", operationId).put("found", value != null).apply {
            value?.let { put("operation", it) }
        }
    }

    private fun domain() = ShoppingDomainService(applicationContext, ShoppingDatabase.get(applicationContext))

    private fun document(value: JSONObject, schema: String, id: String = "result", depth: Int = 0): GenericDocument {
        require(depth <= 6) { "result nesting is too deep" }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>("osnative", id.take(200), schema.take(200))
        value.keys().forEach { name ->
            when (val item = value.get(name)) {
                JSONObject.NULL -> Unit
                is String -> builder.setPropertyString(name, item.take(16_000))
                is Boolean -> builder.setPropertyBoolean(name, item)
                is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, (item as Number).toLong())
                is Number -> builder.setPropertyDouble(name, item.toDouble())
                is JSONObject -> builder.setPropertyDocument(name, document(item, "$schema.$name", "$id-$name", depth + 1))
                is JSONArray -> setArray(builder, name, item, schema, id, depth)
                else -> throw IllegalArgumentException("unsupported result property $name")
            }
        }
        return builder.build()
    }

    private fun setArray(
        builder: GenericDocument.Builder<*>,
        name: String,
        values: JSONArray,
        schema: String,
        id: String,
        depth: Int,
    ) {
        if (values.length() == 0) return
        when (values.get(0)) {
            is String -> builder.setPropertyString(name, *Array(values.length()) { values.getString(it).take(16_000) })
            is Boolean -> builder.setPropertyBoolean(name, *BooleanArray(values.length()) { values.getBoolean(it) })
            is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, *LongArray(values.length()) { values.getLong(it) })
            is Number -> builder.setPropertyDouble(name, *DoubleArray(values.length()) { values.getDouble(it) })
            is JSONObject -> builder.setPropertyDocument(
                name,
                *Array(values.length()) { document(values.getJSONObject(it), "$schema.$name", "$id-$name-$it", depth + 1) },
            )
            else -> throw IllegalArgumentException("unsupported result array $name")
        }
    }

    private fun GenericDocument.requiredString(name: String, maximum: Int): String {
        require(name in propertyNames) { "missing $name" }
        return getPropertyString(name).orEmpty().trim().also {
            require(it.isNotEmpty() && it.length <= maximum) { "$name is invalid" }
        }
    }

    private fun GenericDocument.optionalString(name: String, maximum: Int): String =
        if (name !in propertyNames) "" else getPropertyString(name).orEmpty().trim().also {
            require(it.length <= maximum) { "$name is too long" }
        }

    private fun GenericDocument.requiredLong(name: String): Long {
        require(name in propertyNames && getProperty(name) is LongArray && getPropertyLongArray(name)?.size == 1) { "$name must be one integer" }
        return getPropertyLong(name)
    }

    private fun GenericDocument.optionalLong(name: String): Long? = if (name in propertyNames) {
        require(getProperty(name) is LongArray && getPropertyLongArray(name)?.size == 1) { "$name must be one integer" }
        getPropertyLong(name)
    } else null

    private fun GenericDocument.optionalBoolean(name: String): Boolean? = if (name in propertyNames) {
        require(getProperty(name) is BooleanArray && getPropertyBooleanArray(name)?.size == 1) { "$name must be one boolean" }
        getPropertyBoolean(name)
    } else null

    private fun error(code: Int, message: String) = AppFunctionException(code, message.take(1_000))
    private class FunctionError(val code: Int, message: String) : Exception(message)

    private companion object {
        const val SEARCH = "osnative.shopping.search.v1"
        const val CART_GET = "osnative.shopping.cart.get.v1"
        const val CART_ADD = "osnative.shopping.cart.add.v1"
        const val CART_SET = "osnative.shopping.cart.set_quantity.v1"
        const val CHECKOUT_PREVIEW = "osnative.shopping.checkout.preview.v1"
        const val ORDER_STATUS = "osnative.shopping.orders.status.v1"
        const val REFUND_PREVIEW = "osnative.shopping.refund.preview.v1"
        const val GET_OPERATION = "osnative.shopping.get_operation.v1"
        const val EXTRA_ACTION_ID = "osnative.action_id"
        val ACTION_ID = Regex("action-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
