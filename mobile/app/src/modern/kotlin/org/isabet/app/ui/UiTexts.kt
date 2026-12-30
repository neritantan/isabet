package org.isabet.app.ui

import android.content.Context
import android.content.res.Configuration
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.CuePlayer
import org.isabet.app.R
import org.isabet.core.ui.ResultText
import org.isabet.core.ui.Segment
import org.isabet.core.ui.Template
import org.isabet.core.ui.TipMove
import java.util.Locale

/**
 * Every text of the modern screen in one language: the warnings from
 * alerts.json (text.<language>), the rest from res/values(-<language>).
 * One language per session, the session's own, so the screen and the voice agree.
 */
class UiTexts(ctx: Context, val language: String, alerts: List<JsonObject>) {
    private val res = ctx.createConfigurationContext(
        Configuration(ctx.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) },
    ).resources

    private val alertText: Map<String, String> = alerts.associate {
        it.getValue("id").jsonPrimitive.content to it.getValue("text").jsonObject.getValue(language).jsonPrimitive.content
    }

    private val clips = CuePlayer.clips(ctx, language)

    /**
     * A warning's text, exactly as in alerts.json; with [move], where the bottle has to
     * go, the text of that clip, if the language has it.
     */
    fun alert(id: String, move: TipMove? = null): String = move?.let { clips[it.clip] } ?: alertText[id] ?: id

    fun s(id: Int): String = res.getString(id)

    /** The word under the countdown's digit: "second" for 1 where the language has it. */
    fun seconds(n: Int): String = res.getQuantityString(R.plurals.ui_seconds, n)

    val aligned get() = s(R.string.ui_aligned)
    val alignedSub get() = s(R.string.ui_aligned_sub)
    val dropSeen get() = s(R.string.ui_drop_seen)

    /** The result sentences, filled from the facts, data parts highlighted. */
    fun sentence(f: ResultText.Facts): List<Segment> {
        val values = buildMap {
            f.eye?.let { put("eye", s(if (it == 'r') R.string.result_eye_right else R.string.result_eye_left)) }
            put("drops", res.getQuantityString(R.plurals.result_drop_count, f.drops, f.drops))
            f.seconds?.let { put("seconds", res.getQuantityString(R.plurals.result_seconds, it.toInt(), it.toInt())) }
        }
        val out = ArrayList<Segment>()
        for (sentence in ResultText.sentences(f)) {
            if (out.isNotEmpty()) out += Segment(" ")
            out += Template.fill(s(when (sentence) {
                ResultText.Sentence.DROPS_EYE -> R.string.result_drops_eye
                ResultText.Sentence.DROPS -> R.string.result_drops
                ResultText.Sentence.CLOSED -> R.string.result_closed
            }), values)
        }
        return out
    }

    fun answer(a: ResultText.Answer) = s(when (a) {
        ResultText.Answer.YES -> R.string.result_yes
        ResultText.Answer.NO -> R.string.result_no
        ResultText.Answer.UNSURE -> R.string.result_unsure
    })

    fun line(l: ResultText.Line) = s(when (l) {
        ResultText.Line.LOOKS_IN -> R.string.result_line_in
        ResultText.Line.LOOKS_NOT_IN -> R.string.result_line_not_in
        ResultText.Line.ASK_DOCTOR -> R.string.result_line_doctor
        ResultText.Line.CANNOT_TELL_YET -> R.string.result_line_cannot_tell
        ResultText.Line.CAMERA_MISSED -> R.string.result_line_camera_missed
    })

    fun cloud(c: ResultText.Cloud) = s(when (c) {
        ResultText.Cloud.SAVED -> R.string.cloud_saved
        ResultText.Cloud.QUEUED -> R.string.cloud_queued
        ResultText.Cloud.REJECTED -> R.string.cloud_rejected
    })
}
