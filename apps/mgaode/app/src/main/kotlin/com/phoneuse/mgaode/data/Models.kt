package com.phoneuse.mgaode.data

data class POI(
    val id: Int,
    val name: String,
    val category: String,
    val subCategory: String,
    val rating: Double,
    val reviewCount: Int,
    val address: String,
    val phone: String,
    val city: String,
    val district: String,
    val latitude: Double,
    val longitude: Double,
    val openTime: String,
    val priceRange: String,
    val distance: String,
    val tags: List<String>
)

data class Hotel(
    val id: Int,
    val name: String,
    val rating: Double,
    val reviewCount: Int,
    val ratingText: String,
    val type: String,
    val price: Int,
    val originalPrice: Int,
    val address: String,
    val distance: String,
    val city: String,
    val tags: List<String>
)

data class RouteSet(
    val id: Int,
    val startName: String,
    val endName: String,
    val options: List<RouteOption>
)

data class RouteOption(
    val mode: String,
    val duration: String,
    val distance: String,
    val cost: String,
    val trafficLights: Int,
    val description: String
)

data class Review(
    val id: Int,
    val poiId: Int,
    val userName: String,
    val content: String,
    val rating: Int,
    val date: String
)

data class ServiceIcon(
    val name: String,
    val route: String
)

data class CategoryItem(
    val name: String,
    val icon: String
)

data class RankingItem(
    val name: String,
    val category: String
)

data class Message(
    val id: Int,
    val title: String,
    val content: String,
    val time: String,
    val type: String,
    val read: Boolean
)
