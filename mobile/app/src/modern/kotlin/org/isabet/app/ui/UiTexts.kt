package org.isabet.app.ui

import android.content.Context
import android.content.res.Configuration
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.isabet.app.CuePlayer
import org.isabet.app.R
import org.isabet.core.ui.ResultText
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

    val squeeze get() = s(R.string.ui_squeeze)
    val dropSeen get() = s(R.string.ui_drop_seen)

    fun cloud(c: ResultText.Cloud) = s(when (c) {
        ResultText.Cloud.SAVED -> R.string.cloud_saved
        ResultText.Cloud.QUEUED -> R.string.cloud_queued
        ResultText.Cloud.REJECTED -> R.string.cloud_rejected
    })
}
