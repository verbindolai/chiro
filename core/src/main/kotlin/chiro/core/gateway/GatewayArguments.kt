package chiro.core.gateway

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate

// What a client gives a tool, read and checked: anything else is refused in plain words, not guessed.

internal class BadArguments(
    message: String,
) : Exception(message)

internal fun JsonObject.string(name: String): String? =
    when (val value = this[name]) {
        null, JsonNull -> null
        is JsonPrimitive -> if (value.isString) value.content else throw BadArguments("$name must be a string")
        else -> throw BadArguments("$name must be a string")
    }

/** `placeholders`: 1 to [GatewayTools.MAX_REVEAL] placeholders such as `<IBAN_1>`, each once, in order. */
internal fun JsonObject.placeholders(): List<String> {
    val value = this["placeholders"] ?: throw BadArguments("placeholders is required")
    val items =
        (value as? JsonArray)?.map {
            (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim()
                ?: throw BadArguments("placeholders must be strings such as \"<IBAN_1>\"")
        } ?: throw BadArguments("placeholders must be a list, e.g. [\"<IBAN_1>\", \"<PERSON_2>\"]")
    val wanted = items.distinct().sorted()
    if (wanted.isEmpty() || wanted.size > GatewayTools.MAX_REVEAL) {
        throw BadArguments("name 1 to ${GatewayTools.MAX_REVEAL} placeholders")
    }
    wanted.firstOrNull { !PlanTools.PLACEHOLDER.matches(it) }?.let {
        throw BadArguments("$it is not a placeholder such as <IBAN_1> or <PERSON_2>")
    }
    return wanted
}

internal fun JsonObject.int(
    name: String,
    default: Int,
    range: IntRange,
): Int =
    when (val value = this[name]) {
        null, JsonNull -> default
        is JsonPrimitive ->
            value.content.toIntOrNull()?.coerceIn(range) ?: throw BadArguments("$name must be a whole number")
        else -> throw BadArguments("$name must be a whole number")
    }

/** A list of strings; none when it is missing. */
internal fun JsonObject.strings(name: String): List<String> =
    when (val value = this[name]) {
        null, JsonNull -> emptyList()
        is JsonArray ->
            value.map {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                    ?: throw BadArguments("$name must be a list of strings")
            }
        else -> throw BadArguments("$name must be a list of strings")
    }

internal fun JsonObject.date(name: String): LocalDate? =
    string(name)?.let {
        runCatching { LocalDate.parse(it.trim()) }.getOrNull()
            ?: throw BadArguments("$name must be a date, YYYY-MM-DD")
    }

internal fun pageRange(value: String): IntRange {
    val match =
        Regex("^\\s*(\\d{1,5})\\s*(?:-\\s*(\\d{1,5})\\s*)?$").find(value)
            ?: throw BadArguments("pages must be a page or a range, e.g. \"3\" or \"4-9\"")
    val first = match.groupValues[1].toInt()
    val last = match.groupValues[2].takeIf { it.isNotEmpty() }?.toInt() ?: first
    if (first < 1 || last < first) throw BadArguments("pages must be a page or a range, e.g. \"3\" or \"4-9\"")
    return first..last
}
