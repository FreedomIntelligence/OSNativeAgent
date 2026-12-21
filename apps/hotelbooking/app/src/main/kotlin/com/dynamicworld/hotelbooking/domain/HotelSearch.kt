package com.dynamicworld.hotelbooking.domain

import com.dynamicworld.hotelbooking.database.entities.Hotel
import com.dynamicworld.search.KeywordSearch
import com.dynamicworld.search.SearchVocabulary

fun Hotel.matchesKeywordSearch(query: String): Boolean =
    KeywordSearch.matches(query, listOf(name, location), SearchVocabulary.places)
