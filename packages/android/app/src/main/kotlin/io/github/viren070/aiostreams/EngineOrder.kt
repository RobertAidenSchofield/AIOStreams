package io.github.viren070.aiostreams

internal class EngineOrder(onda: Boolean) {
    val engines = listOfNotNull("onda".takeIf { onda }, "exoplayer", "mpv")

    fun first(choice: String): String = choice.takeIf { it in engines } ?: engines.first()

    fun next(choice: String, active: String): String? {
        if (choice != "auto") return null
        val index = engines.indexOf(active)
        return if (index < 0) null else engines.getOrNull(index + 1)
    }
}
