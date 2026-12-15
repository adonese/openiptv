package dev.mohamed.openiptv.data

enum class BufferProfile(val label: String, val description: String) {
    LOW_LATENCY("Low latency", "Faster startup and channel zapping, with more rebuffer risk."),
    BALANCED("Balanced", "Default balance of startup speed and reliability."),
    STABLE("Stable / weak networks", "Starts slower and keeps more buffer for weak providers or Wi-Fi."),
}
