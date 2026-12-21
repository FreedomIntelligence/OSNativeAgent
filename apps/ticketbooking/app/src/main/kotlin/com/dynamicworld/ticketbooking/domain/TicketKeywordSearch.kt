package com.dynamicworld.ticketbooking.domain

import com.dynamicworld.ticketbooking.database.entities.Trip
import com.dynamicworld.search.KeywordSearch
import com.dynamicworld.search.SearchVocabulary

fun matchesPlaceSearch(place: String, query: String): Boolean =
    KeywordSearch.matches(query, listOf(place, placeCode(place)), SearchVocabulary.places)
fun Trip.matchesKeywordSearch(query: String): Boolean = KeywordSearch.matches(query,
    listOf(trip_id, origin, destination, placeCode(origin), placeCode(destination)), SearchVocabulary.places)

fun placeCode(place: String): String = when (place.trim().lowercase()) {
    "shanghai" -> "SHA"
    "beijing" -> "PEK"
    "shenzhen" -> "SZX"
    "guangzhou" -> "CAN"
    "hangzhou" -> "HGH"
    "chengdu" -> "CTU"
    "new york" -> "NYC"
    "san francisco" -> "SFO"
    "london" -> "LON"
    "paris" -> "PAR"
    else -> place.filter(Char::isLetter).uppercase().take(3).padEnd(3, '·')
}
