package com.dynamicworld.sms.domain

import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.search.KeywordSearch
import com.dynamicworld.search.SearchVocabulary

fun Message.matchesKeywordSearch(query: String, extraFields: List<String> = emptyList()): Boolean =
    KeywordSearch.matches(query, listOf(body, address, sender_name) + extraFields)
