package org.osnative.alarm

import android.net.Uri

object AlarmContract {
    const val BINDING_AUTHORITY = "org.osnative.alarm.binding"
    const val RESEARCH_AUTHORITY = "org.osnative.alarm.research"
    val STATE_URI: Uri = Uri.parse("content://$BINDING_AUTHORITY/state")

    const val CREATE_ALARM = "create_alarm"
    const val SEARCH_ALARM = "search_alarm"
    const val MODIFY_ALARM = "modify_alarm"
    const val DELETE_ALARM = "delete_alarm"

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
    const val STATUS_USER_ACTION_REQUIRED = "user_action_required"

    val BINDING_METHODS = setOf(CREATE_ALARM, SEARCH_ALARM, MODIFY_ALARM, DELETE_ALARM)
}
