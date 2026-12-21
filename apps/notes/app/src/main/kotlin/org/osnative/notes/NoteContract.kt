package org.osnative.notes

import android.net.Uri

object NoteContract {
    const val BINDING_AUTHORITY = "org.osnative.notes.binding"
    const val RESEARCH_AUTHORITY = "org.osnative.notes.research"
    val STATE_URI: Uri = Uri.parse("content://$BINDING_AUTHORITY/state")

    const val CREATE_NOTE = "create_note"
    const val SEARCH_NOTES = "search_notes"
    const val MODIFY_NOTE = "modify_note"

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

    val BINDING_METHODS = setOf(CREATE_NOTE, SEARCH_NOTES, MODIFY_NOTE)
}
