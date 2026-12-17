package com.wifiradar.app.model

data class RadarState(
    val phase: String = "scan",
    val cal: Float = 0f,
    val pps: Int = 0,
    val mv: Double = 0.0,
    val thr: Double = 0.0,
    val ratio: Float = 0f,
    val human: Boolean = false,
    val periodic: Boolean = false,
    val obj: Boolean = false,
    val dist: Float = -1f,
    val ssid: String = "",
    val ch: Int = 0,
    val rssi: Int = 0,
    val up: Int = 0,
    val temp: Float = -1f,
    val thermal: Boolean = false,
    val treason: Int = 0,
    val tcool: Int = 0
)

sealed interface ConnStatus {
    data object Disconnected : ConnStatus
    data object NeedsPermission : ConnStatus
    data class Connected(val fw: String) : ConnStatus
}

// ev: human_in, human_out, calibrated, object
data class RadarEvent(val timeMs: Long, val ev: String)
