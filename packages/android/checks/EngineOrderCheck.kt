package io.github.viren070.aiostreams

fun main() {
    for (available in listOf(false, true)) {
        val order = EngineOrder(available)
        val expected = if (available) listOf("onda", "exoplayer", "mpv") else listOf("exoplayer", "mpv")
        check(order.engines == expected)
        check(order.first("auto") == expected.first())
        check(order.first("unknown") == expected.first())
        check(order.first("onda") == expected.first())
        check(order.next("auto", "unknown") == null)
        for ((index, engine) in expected.withIndex()) {
            check(order.first(engine) == engine)
            check(order.next("auto", engine) == expected.getOrNull(index + 1))
            for (manual in expected) check(order.next(manual, engine) == null)
        }
        println("PASS $expected")
    }
}
