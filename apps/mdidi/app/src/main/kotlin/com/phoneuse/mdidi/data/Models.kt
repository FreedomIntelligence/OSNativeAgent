package com.phoneuse.mdidi.data

data class ServiceItem(
    val id: Int,
    val name: String,
    val icon: String,
    val route: String
)

data class VehicleType(
    val id: Int,
    val name: String,
    val category: String,
    val basePrice: Double,
    val pricePerKm: Double,
    val waitTime: String,
    val description: String = ""
)

data class Location(
    val id: Int,
    val name: String,
    val address: String,
    val city: String,
    val distance: String = "",
    val category: String = "",
    val latitude: Double? = null,
    val longitude: Double? = null,
)

data class Order(
    val id: Int,
    val serviceType: String,
    val vehicleType: String,
    val fromName: String,
    val fromAddress: String,
    val toName: String,
    val toAddress: String,
    val price: Double,
    val driverName: String,
    val driverPhone: String,
    val carModel: String,
    val carNumber: String,
    val status: String,
    val date: String,
    val duration: String,
    val distance: String,
    val rating: Int = 0
)

data class Coupon(
    val id: Int,
    val title: String,
    val amount: Double,
    val minPrice: Double,
    val serviceType: String,
    val expireDate: String,
    val isUsed: Boolean = false
)

data class Message(
    val id: Int,
    val title: String,
    val content: String,
    val type: String,
    val date: String,
    val isRead: Boolean = false
)

data class City(
    val id: Int,
    val name: String,
    val isHot: Boolean = false
)

data class BusRoute(
    val id: Int,
    val name: String,
    val fromCity: String,
    val toCity: String,
    val price: Double,
    val schedule: String
)

data class SavedAddress(
    val id: Int,
    val tag: String,
    val name: String,
    val address: String
)
