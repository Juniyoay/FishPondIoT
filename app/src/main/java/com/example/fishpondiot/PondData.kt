package com.example.fishpondiot

data class PondData(
    val temperature: Double = 0.0,
    val feed_level: Int = 0,
    val lamp_status: String = "OFF", // ON, OFF, AUTO
    val manual_feed: Int = 0,
    val feeding_time: String = "08:00"
)

data class PondControl(
    val manual_feed: Int = 0,
    val lamp_status: String = "OFF",
    val feeding_time: String = "08:00"
)
