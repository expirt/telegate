package desu.inugram.helpers.theme

import desu.inugram.InuConfig

object MonetStyle {
    const val CLASSIC = 0
    const val MATERIAL3 = 1
    const val EXPRESSIVE = 2

    // entiny: the Material 3 & Expressive sets live next to the classic one as monet_<name>_m3.attheme
    @JvmStatic
    fun asset(name: String?): String? {
        if (name == null || InuConfig.MONET_STYLE.value == CLASSIC) return name
        if (!name.startsWith("monet_") || !name.endsWith(".attheme")) return name
        return name.removeSuffix(".attheme") + "_m3.attheme"
    }
}
