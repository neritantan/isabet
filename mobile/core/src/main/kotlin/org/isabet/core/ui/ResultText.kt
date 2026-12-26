package org.isabet.core.ui

import org.isabet.core.SessionResult
import org.isabet.core.UploadStatus
import kotlin.math.floor

/** A piece of a filled text; [highlight] ones come from data. */
data class Segment(val text: String, val highlight: Boolean = false)

/**
 * Texts with {name} placeholders, from the screen's language files: the
 * order of the words is the language's own. Filled values are highlighted.
 */
object Template {
    private val PLACEHOLDER = Regex("\\{(\\w+)\\}") // "}" escaped: Android's ICU regex needs it

    fun fill(template: String, values: Map<String, String>): List<Segment> {
        val out = ArrayList<Segment>()
        var at = 0
        for (m in PLACEHOLDER.findAll(template)) {
            if (m.range.first > at) out += Segment(template.substring(at, m.range.first))
            val v = values[m.groupValues[1]] ?: error("no value for ${m.value} in \"$template\"")
            out += Segment(v, highlight = true)
            at = m.range.last + 1
        }
        if (at < template.length) out += Segment(template.substring(at))
        return out
    }
}

/**
 * What the result screen says, from the real result only (docs/android-ui.md,
 * 5.7), as keys: the words come from the screen's language files.
 */
object ResultText {
    /** The sentences of the result, in order; unknown parts are left out, never guessed. */
    enum class Sentence {
        /** "{eye} gözüne {drops} damlattın." */
        DROPS_EYE,

        /** "{drops} damlattın." (eye unknown) */
        DROPS,

        /** "Gözün {seconds} kapalı kaldı." */
        CLOSED,
    }

    /** The data in the sentences: eye 'l' / 'r' or null, drops, whole seconds or null. */
    data class Facts(val eye: Char?, val drops: Int, val seconds: Long?)

    fun facts(r: SessionResult) = Facts(circledEye(r), r.dropCount, seconds(r.eyeClosedS))

    fun sentences(f: Facts): List<Sentence> = buildList {
        if (f.drops > 0) add(if (f.eye != null) Sentence.DROPS_EYE else Sentence.DROPS)
        if (f.seconds != null) add(Sentence.CLOSED)
    }

    /** Seconds rounded half up; null when unknown or not a number. */
    fun seconds(s: Double?): Long? = s?.takeIf { it.isFinite() && it >= 0 }?.let { floor(it + 0.5).toLong() }

    /** Which eye the face drawing circles (mirrored like the preview: right eye on the right). */
    fun circledEye(r: SessionResult): Char? = when (r.eye) {
        "right" -> 'r'
        "left" -> 'l'
        else -> null
    }

    enum class Answer { YES, NO, UNSURE }

    fun answer(r: SessionResult): Answer = when (r.enteredEye.decision) {
        "yes" -> Answer.YES
        "no" -> Answer.NO
        else -> Answer.UNSURE
    }

    enum class Line { LOOKS_IN, LOOKS_NOT_IN, ASK_DOCTOR, CANNOT_TELL_YET, CAMERA_MISSED }

    /**
     * The lines under the answer. [judged]: a model judges whether the drop
     * went in; without one (Android today) "unsure" says that the app cannot
     * tell yet, not that the camera missed it.
     */
    fun answerLines(a: Answer, judged: Boolean): List<Line> = when (a) {
        Answer.YES -> listOf(Line.LOOKS_IN)
        Answer.NO -> listOf(Line.LOOKS_NOT_IN, Line.ASK_DOCTOR)
        Answer.UNSURE -> listOf(if (judged) Line.CAMERA_MISSED else Line.CANNOT_TELL_YET)
    }

    enum class Cloud { SAVED, QUEUED, REJECTED }

    /** The cloud line: only once the answer has come, none without a key. */
    fun cloud(status: UploadStatus?): Cloud? = when (status) {
        UploadStatus.SAVED -> Cloud.SAVED
        UploadStatus.QUEUED -> Cloud.QUEUED
        UploadStatus.REJECTED -> Cloud.REJECTED
        UploadStatus.DISABLED, null -> null
    }
}
