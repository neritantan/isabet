package org.isabet.core.plan

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.core.AtomicFile
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

/**
 * The plan in one file on the phone. Without a file, or with one that cannot be read, the
 * plan is empty and the app works as it does without a plan. [log] gets exception class
 * names only: a message could quote a medicine's name.
 */
class PlanStore(private val file: File, private val log: (String) -> Unit = {}) {
    fun load(): PlanBook = try {
        if (file.isFile) PlanJson.read(file.readText()) else PlanBook()
    } catch (e: Exception) {
        log("plan not readable: ${e.javaClass.simpleName}")
        PlanBook()
    }

    /** False: it could not be written; the old file is still there. */
    fun save(book: PlanBook): Boolean = try {
        AtomicFile.write(file, PlanJson.write(book))
        true
    } catch (e: Exception) {
        log("plan not saved: ${e.javaClass.simpleName}")
        false
    }
}

/** [PlanBook] as JSON. */
object PlanJson {
    fun write(b: PlanBook): String = JsonObject(
        mapOf(
            "version" to JsonPrimitive(1),
            "medicines" to JsonArray(b.medicines.map(::medicine)),
            "done" to JsonArray(b.done.map { (d, at) -> JsonObject(dose(d) + ("done_at" to JsonPrimitive(at.toString()))) }),
            "last_drop" to text(b.lastDrop),
        ),
    ).toString()

    /** Throws on anything it does not understand: half a plan would be worse than none. */
    fun read(text: String): PlanBook {
        val o = Json.parseToJsonElement(text).jsonObject
        require(o.getValue("version").jsonPrimitive.int == 1)
        return PlanBook(
            medicines = o.getValue("medicines").jsonArray.map { readMedicine(it.jsonObject) },
            done = o.getValue("done").jsonArray.map { it.jsonObject }.associate { readDose(it) to Instant.parse(it.string("done_at")!!) },
            lastDrop = o.string("last_drop")?.let(Instant::parse),
        )
    }

    private fun medicine(m: Medicine) = JsonObject(
        mapOf(
            "id" to JsonPrimitive(m.id),
            "name" to text(m.answers.name),
            "eye" to JsonPrimitive(m.answers.eye.name),
            "days" to JsonArray(m.answers.days.sorted().map { JsonPrimitive(it.name) }),
            "times" to JsonArray(m.answers.times.map { JsonPrimitive(it.toString()) }),
            "length" to (m.answers.length?.let { JsonPrimitive(it) } ?: JsonNull),
            "first_day" to text(m.firstDay),
            "from" to text(m.from),
            "until" to text(m.until),
            "removed" to JsonPrimitive(m.removed),
        ),
    )

    private fun readMedicine(o: JsonObject) = Medicine(
        id = o.string("id")!!,
        answers = MedicineAnswers(
            name = o.string("name"),
            eye = PlanEye.valueOf(o.string("eye")!!),
            days = o.getValue("days").jsonArray.map { DayOfWeek.valueOf(it.jsonPrimitive.content) }.toSet(),
            times = o.getValue("times").jsonArray.map { LocalTime.parse(it.jsonPrimitive.content) },
            length = o.getValue("length").jsonPrimitive.intOrNull,
        ),
        firstDay = LocalDate.parse(o.string("first_day")!!),
        from = LocalDateTime.parse(o.string("from")!!),
        until = o.string("until")?.let(LocalDateTime::parse),
        removed = o.string("removed") == "true",
    )

    private fun dose(d: Dose) = mapOf("medicine" to JsonPrimitive(d.medicine), "eye" to text(d.eye), "at" to text(d.at))

    private fun readDose(o: JsonObject) =
        Dose(o.string("medicine")!!, o.string("eye")?.let(Eye::valueOf), LocalDateTime.parse(o.string("at")!!))

    private fun text(v: Any?) = v?.let { JsonPrimitive(it.toString()) } ?: JsonNull

    private fun JsonObject.string(name: String): String? = getValue(name).jsonPrimitive.contentOrNull
}
