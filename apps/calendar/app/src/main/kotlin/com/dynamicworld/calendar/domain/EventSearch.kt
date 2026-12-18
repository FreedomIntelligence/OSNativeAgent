package com.dynamicworld.calendar.domain

import com.dynamicworld.calendar.database.entities.Event
import com.dynamicworld.search.KeywordSearch
import com.dynamicworld.search.SearchVocabulary

fun Event.matchesKeywordSearch(query: String): Boolean = KeywordSearch.matches(query,
    listOf(title, location, description, attendees, calendar_name, source_app))
