package org.osnative.collections

import android.net.Uri

object CollectionContract {
    const val BINDING_AUTHORITY = "org.osnative.collections.binding"
    const val RESEARCH_AUTHORITY = "org.osnative.collections.research"
    val STATE_URI: Uri = Uri.parse("content://$BINDING_AUTHORITY/state")

    const val ADD_COLLECTION = "add_collection"
    const val QUERY_COLLECTION = "query_collection"
    const val DELETE_COLLECTION = "delete_collection"

    const val ARGUMENTS_JSON = "arguments_json"
    const val ACTION_ID = "action_id"
    const val STATUS = "status"
    const val RESULT_JSON = "result_json"
    const val ERROR_CODE = "error_code"
    const val ERROR_MESSAGE = "error_message"

    const val STATUS_OK = "ok"
    const val STATUS_NO_DATA = "no_data"
    const val STATUS_FAILED = "failed"
    const val STATUS_UNAVAILABLE = "unavailable"

    val BINDING_METHODS = setOf(ADD_COLLECTION, QUERY_COLLECTION, DELETE_COLLECTION)
}
