package com.canakkale.next.model

data class TripHistoryEntry(
    val plate: String,
    val line: String,
    val startTime: String,
    val dir: String = "",
    val fromStop: String = "",
    val dosya: String = "",
    val isLocalLive: Boolean = false
) {
    val startMinutes: Int = parseClockMinutes(startTime) ?: -1
    /** 05:00 işletme günü sırası: 05:00..23:59 önde, gece 00:00..04:59 (Ç9 gece vb.) sonda. */
    val serviceSortMinutes: Int = when {
        startMinutes < 0 -> -1
        startMinutes < 300 -> startMinutes + 1440
        else -> startMinutes
    }
    val normalizedPlate: String = normalizeTr(plate)
    val normalizedLine: String = normalizeTr(line)
}

data class TripHistoryDateMeta(
    val date: String,
    val count: Int,
    val updatedAt: String
)

data class TripHistoryIndex(
    val dates: List<TripHistoryDateMeta>,
    val updatedAt: String,
    val fromRemote: Boolean
)

data class TripHistoryDayData(
    val date: String,
    val updatedAt: String,
    val trips: List<TripHistoryEntry>,
    val fromRemote: Boolean,
    val hasLocalMerge: Boolean
)

enum class HistoryGroupMode {
    /** Sadece hat seçiliyse: her kart o gün o hatta çalışmış bir aracı temsil eder. */
    BY_LINE,
    /** Hat seçilmeden plaka girildiyse (veya ikisi birlikteyse): her kart bir plaka-hat grubudur. */
    BY_PLATE
}

data class TripHistoryGroupItem(
    val id: String,
    val mode: HistoryGroupMode,
    val plate: String,
    val line: String,
    val dosyaLabel: String,
    val tripTimes: List<String>,
    val vehicleModel: String,
    val showPlateInHeader: Boolean
)
