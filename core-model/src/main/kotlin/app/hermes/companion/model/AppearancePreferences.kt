package app.hermes.companion.model

/** Persisted choices use stable values rather than enum ordinals. */
enum class AppearanceMode(val wireValue: String) {
    SYSTEM("system"), LIGHT("light"), DARK("dark");

    companion object {
        fun fromWireValue(value: String?): AppearanceMode =
            entries.firstOrNull { it.wireValue == value } ?: SYSTEM
    }
}

enum class InterfaceStyle(val wireValue: String) {
    DEFAULT("default"), CLASSIC("classic");

    companion object {
        fun fromWireValue(value: String?): InterfaceStyle =
            entries.firstOrNull { it.wireValue == value } ?: DEFAULT
    }
}

data class AppearancePreferences(
    val mode: AppearanceMode = AppearanceMode.SYSTEM,
    val interfaceStyle: InterfaceStyle = InterfaceStyle.DEFAULT,
    val classicUnlocked: Boolean = false,
)
