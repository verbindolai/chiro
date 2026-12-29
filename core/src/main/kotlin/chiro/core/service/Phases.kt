package chiro.core.service

/** Where a change spent its time, for the log. */
internal class Phases {
    private val start = System.nanoTime()
    private var last = start
    private val parts = mutableListOf<String>()

    fun mark(name: String) {
        val now = System.nanoTime()
        parts += "$name ${(now - last) / 1_000_000} ms"
        last = now
    }

    val total: Long get() = (System.nanoTime() - start) / 1_000_000

    override fun toString() = parts.joinToString(", ")
}
