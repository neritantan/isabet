package org.isabet.core.plan

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.DayOfWeek

class PlanStoreTest {
    @TempDir lateinit var dir: File
    private val log = ArrayList<String>()
    private val file get() = dir.resolve("plan/plan.json")
    private val store get() = PlanStore(file) { log += it }

    private val book = PlanBook()
        .add(MedicineAnswers("  Blue \"bottle\"  ", PlanEye.BOTH, setOf(DayOfWeek.FRIDAY, DayOfWeek.MONDAY), times("21:00", "09:00", "21:00"), 14), at("2027-01-06T08:00:12.5"))
        .add(MedicineAnswers(times = times("09:00")), at("2027-01-06T08:00"), "b")
        .markDone(Dose("b", null, at("2027-01-06T09:00")), moment("2027-01-06T09:03"))
        .dropAt(moment("2027-01-06T09:03"))
        .change("b", MedicineAnswers(eye = PlanEye.LEFT, times = times("10:00")), at("2027-01-07T08:00"))

    @Test
    fun `what is saved comes back`() {
        assertTrue(store.save(book))
        assertEquals(book, store.load())
        assertEquals("Blue \"bottle\"", store.load().medicines.first().answers.name)
        assertEquals(times("09:00", "21:00"), store.load().medicines.first().answers.times)
        assertTrue(log.isEmpty())
    }

    @Test
    fun `no file, an empty, a broken or a foreign one is an app without a plan`() {
        assertEquals(PlanBook(), store.load())
        file.parentFile.mkdirs()
        val whole = PlanJson.write(book)
        val bad = listOf("", "{", "[]", "null", whole.dropLast(20), whole.replace("\"version\":1", "\"version\":2"), whole.replace("BOTH", "THIRD"),
            whole.replace("09:00", "29:00"), whole.replace("\"times\":[\"10:00\"]", "\"times\":[]"))
        for (text in bad) {
            file.writeText(text)
            assertEquals(PlanBook(), store.load(), text.take(40))
        }
        assertEquals(bad.size, log.size)
        // and a new plan can still be saved
        assertTrue(store.save(book))
        assertEquals(book, store.load())
    }

    @Test
    fun `where it cannot be written, the app hears it and goes on`() {
        dir.resolve("plan").writeText("a file where the folder should be")
        assertTrue(!store.save(book))
        assertEquals(PlanBook(), store.load())
    }

    @Test
    fun `no medicine's name in a log line or a text for logs`() {
        file.parentFile.mkdirs()
        file.writeText(PlanJson.write(book).replace("\"until\"", "\"Blue\"").dropLast(1))
        store.load()
        store.save(book)
        val planned = book.dosesOn(at("2027-01-08T00:00").toLocalDate(), at("2027-01-08T00:00")).first()
        for (s in log + book.toString() + planned.toString() + Today.Due(planned, 3).toString()) assertTrue("Blue" !in s && "bottle" !in s, s)
    }
}
