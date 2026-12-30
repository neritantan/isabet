package org.isabet.app.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.PathParser
import org.isabet.core.plan.DayMark
import org.isabet.core.ui.Spoken
import org.isabet.core.ui.WarningIcon

/** One SVG path: data, fill (null: none), stroke and its width, dashes (in the view box's units). */
class Shape(d: String, val fill: Int?, val stroke: Int? = Theme.NAVY, val strokeW: Float = 6f, val dash: FloatArray? = null) {
    val path: Path = PathParser.createPathFromPathData(d)
}

/**
 * Draws the design's SVG shapes (docs/android-ui.md section 8 and the html
 * drawings) on a canvas: [shapes] in a [vw] x [vh] view box, fitted into
 * the box at ([x], [y]) of [w] x [h] px. Paints are reused; strokes scale with
 * the view box, dashes too.
 */
class Drawing(val vw: Float, val vh: Float, val shapes: List<Shape>) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    fun draw(c: Canvas, x: Float, y: Float, w: Float, h: Float) {
        val s = minOf(w / vw, h / vh)
        c.save()
        c.translate(x + (w - vw * s) / 2, y + (h - vh * s) / 2)
        c.scale(s, s)
        for (sh in shapes) {
            sh.fill?.let { fill.color = it; c.drawPath(sh.path, fill) }
            sh.stroke?.let {
                stroke.color = it
                stroke.strokeWidth = sh.strokeW
                stroke.pathEffect = sh.dash?.let { d -> android.graphics.DashPathEffect(d, 0f) }
                c.drawPath(sh.path, stroke)
            }
        }
        c.restore()
    }
}

/** The design's drawings. */
object Drawings {
    private val N = Theme.NAVY
    private val H = Theme.HIGHLIGHT

    private fun icon(vararg s: Shape) = Drawing(96f, 96f, s.toList())

    private val FACE = "M20 44A28 30 0 0 1 76 44C76 66 64 78 48 78S20 66 20 44Z"
    private val PHONE = "M16 20H34Q40 20 40 26V70Q40 76 34 76H16Q10 76 10 70V26Q10 20 16 20Z"
    private val HEAD = "M30 50L16 56L27 66A24 24 0 1 0 30 50Z"
    private val OPEN_EYE = "M12 48Q48 6 84 48Q48 90 12 48Z"
    private val LID = "M12 42Q48 82 84 42"
    private val BOTTLE = "M37 16H59Q62 16 62 19V48L54 58L51 74H45L42 58L34 48V19Q34 16 37 16Z"

    /** Section 8, view box 96 x 96, navy stroke 6. */
    val ICONS: Map<WarningIcon, Drawing> = mapOf(
        WarningIcon.FACE_MISSING to icon(Shape(FACE, H, dash = floatArrayOf(9f, 11f)), Shape("M38 40V42M58 40V42M38 58Q48 65 58 58", null)),
        WarningIcon.HEAD_STRAIGHT to icon(Shape(FACE, H), Shape("M38 40V42M58 40V42M38 58Q48 65 58 58M48 88V92M48 4V8", null)),
        WarningIcon.EYE_HIDDEN to icon(Shape(OPEN_EYE, H), Shape("M48 38A10 10 0 0 1 48 58A10 10 0 0 1 48 38ZM18 80L78 16", null)),
        WarningIcon.BOTTLE_MISSING to icon(Shape(BOTTLE, H), Shape("M34 30H62M8 26V8H24M72 8H88V26M88 70V88H72M24 88H8V70", null)),
        WarningIcon.TOO_DARK to icon(Shape("M38 68V62C30 56 25 49 25 40A23 23 0 0 1 71 40C71 49 66 56 58 62V68Z", H), Shape("M40 80H56M44 90H52", null)),
        WarningIcon.TOO_CLOSE_TO_CAMERA to icon(Shape(PHONE, H), Shape("M52 48H88M73 32L89 48L73 64", null)),
        WarningIcon.TOO_FAR_FROM_CAMERA to icon(Shape(PHONE, H), Shape("M88 48H54M69 32L53 48L69 64", null)),
        WarningIcon.TILT_BACK to icon(Shape(HEAD, H), Shape("M22 30Q46 2 74 24M77 8L76 27L57 27", null)),
        WarningIcon.TILT_FORWARD to icon(Shape(HEAD, H), Shape("M78 26Q50 2 24 22M20 6L21 25L40 25", null)),
        WarningIcon.HOLD_STEADY to icon(Shape("M36 12H60Q68 12 68 20V76Q68 84 60 84H36Q28 84 28 76V20Q28 12 36 12Z", H), Shape("M12 32V64M84 32V64", null)),
        WarningIcon.TIP_NOT_ALIGNED to icon(
            Shape("M36 18A30 30 0 0 1 36 78A30 30 0 0 1 36 18Z", null, dash = floatArrayOf(9f, 11f)),
            Shape("M78 30C78 30 90 44 90 52A12 11 0 0 1 66 52C66 44 78 30 78 30Z", H), Shape("M58 48H34M44 38L34 48L44 58", null),
        ),
        WarningIcon.TIP_TOO_CLOSE to icon(
            Shape("M36 8C36 8 64 42 64 60A28 27 0 0 1 8 60C8 42 36 8 36 8Z", Theme.PEACH_BRIGHT),
            Shape("M36 46A14 14 0 0 1 36 74A14 14 0 0 1 36 46Z", null, dash = floatArrayOf(9f, 11f)), Shape("M82 72V26M70 38L82 25L94 38", null),
        ),
        WarningIcon.CLOSE_EYE to icon(Shape(LID, null), Shape("M20 60L14 70M37 69L34 81M59 69L62 81M76 60L82 70", null)),
        WarningIcon.DO_NOT_SQUEEZE to icon(Shape(LID, null), Shape("M28 82Q38 72 48 82T68 82", null)),
        WarningIcon.TIME_UP to icon(Shape(OPEN_EYE, H), Shape("M48 38A10 10 0 0 1 48 58A10 10 0 0 1 48 38Z", N)),
    )

    /** The bottle alone (neutral aiming dial). */
    val BOTTLE_ONLY = icon(Shape(BOTTLE, H))

    /** The wait for a dose. */
    val CLOCK = icon(Shape("M48 8A40 40 0 1 1 48 88A40 40 0 1 1 48 8Z", H), Shape("M48 24V48L64 58", null))

    /** [BOTTLE] with its tip at ([x], [y]), [k] times as large. */
    private fun bottle(x: Float, y: Float, k: Float): String {
        fun p(dx: Int, dy: Int) = "${x + dx * k} ${y + dy * k}"
        return "M${p(-11, -58)}L${p(11, -58)}Q${p(14, -58)} ${p(14, -55)}L${p(14, -26)}L${p(6, -16)}L${p(3, 0)}L${p(-3, 0)}L${p(-6, -16)}L${p(-14, -26)}L${p(-14, -55)}Q${p(-14, -58)} ${p(-11, -58)}Z"
    }

    private fun scene(vararg s: Shape) = Drawing(240f, 200f, s.toList())

    /** The guide's cards, in the icons' style, view box 240 x 200. */
    val GUIDE: Map<Spoken, Drawing> = mapOf(
        // a phone on a table, a light
        Spoken.GUIDE_PLACE to scene(
            Shape("M24 182H216", null),
            Shape("M88 36H152Q164 36 164 48V170Q164 182 152 182H88Q76 182 76 170V48Q76 36 88 36Z", H),
            Shape("M112 50H128", null), Shape("M96 104C96 84 106 76 120 76S144 84 144 104C144 122 134 132 120 132S96 122 96 104Z", Theme.WHITE),
            Shape("M112 98V100M128 98V100M112 114Q120 120 128 114", null, strokeW = 5f),
            Shape("M206 34A14 14 0 0 1 206 62A14 14 0 0 1 206 34Z", Theme.PEACH_BRIGHT), Shape("M206 14V20M206 76V82M172 48H178M234 48H240M182 24L187 29M230 24L225 29M182 72L187 67M230 72L225 67", null, strokeW = 5f),
        ),
        // a face that looks straight ahead, in the camera's frame
        Spoken.GUIDE_LOOK to scene(
            Shape("M60 44V28Q60 16 72 16H88M152 16H168Q180 16 180 28V44M180 156V172Q180 184 168 184H152M88 184H72Q60 184 60 172V156", null),
            Shape("M78 96A42 46 0 0 1 162 96C162 130 144 150 120 150S78 130 78 96Z", H),
            Shape("M90 94Q103 78 116 94Q103 110 90 94ZM124 94Q137 78 150 94Q137 110 124 94Z", Theme.WHITE, strokeW = 4f),
            Shape("M103 89A5 5 0 0 1 103 99A5 5 0 0 1 103 89ZM137 89A5 5 0 0 1 137 99A5 5 0 0 1 137 89Z", N, null), Shape("M106 126Q120 136 134 126", null, strokeW = 5f),
        ),
        // a head from the side, tilted back, the bottle above its eye
        Spoken.GUIDE_TILT to scene(
            Shape("M112 150L104 196M158 160Q160 182 178 196", null),
            Shape("M171 91C153 73 130 72 114 87L91 92Q86 94 89 99L93 104Q86 105 86 112Q80 112 81 119Q70 128 78 139L99 152C107 164 124 173 141 170C165 166 181 148 184 131C187 115 181 101 171 91Z", H),
            Shape("M114 96Q124 98 126 107", null, strokeW = 5f),
            Shape(bottle(108f, 62f, 0.72f), Theme.WHITE),
            Shape("M190 62Q216 86 206 124M224 111L206 124L197 104", null, strokeW = 5f),
        ),
        // a drop on its way to an eye that closes
        Spoken.GUIDE_SQUEEZE to scene(
            Shape(bottle(120f, 72f, 1.05f), H),
            Shape("M120 84C120 84 132 97 132 105A12 11 0 0 1 108 105C108 97 120 84 120 84Z", Theme.DROP_BLUE, strokeW = 5f),
            Shape("M62 136Q120 184 178 136", null), Shape("M76 156L66 168M102 168L97 183M138 168L143 183M164 156L174 168", null),
        ),
    )

    /** My eye care. */
    val EYE = icon(Shape(OPEN_EYE, Theme.WHITE), Shape("M48 36A12 12 0 0 1 48 60A12 12 0 0 1 48 36Z", N))

    /** Opening screen drop with a calm face, 190 x 236 dp. */
    val OPENING_DROP = Drawing(190f, 236f, listOf(
        Shape("M95 8C95 8 182 104 182 148A87 80 0 0 1 8 148C8 104 95 8 95 8Z", H, strokeW = 7f),
        Shape("M50 142Q63 154 76 142M114 142Q127 154 140 142M74 176Q95 194 116 176", null, strokeW = 7f),
    ))

    /** Preparation drop, 50 x 64 view box. */
    private const val PROGRESS_DROP = "M25 4C25 4 46 28 46 41A21 19 0 0 1 4 41C4 28 25 4 25 4Z"
    val DROP_FULL = Drawing(50f, 64f, listOf(Shape(PROGRESS_DROP, N, strokeW = 5f)))
    val DROP_EMPTY = Drawing(50f, 64f, listOf(Shape(PROGRESS_DROP, Theme.WHITE, strokeW = 5f)))

    /** Time-up check, view box 84. */
    val BIG_CHECK = Drawing(84f, 84f, listOf(Shape("M18 44L36 61L67 25", null, strokeW = 11f)))

    /** Result face, view box 220 x 168 (eye circle drawn separately). */
    val CALM_FACE_BASE = listOf(
        Shape("M42 100C36 34 72 6 110 6S184 34 178 100C178 142 146 166 110 166S42 142 42 100Z", android.graphics.Color.parseColor("#F6D9C6"), null),
        Shape("M42 92C32 30 70 4 110 4S188 30 178 92C172 62 154 44 128 40C104 52 72 48 58 62C48 70 44 80 42 92Z", Theme.WHITE, null),
    )
    val CALM_FACE_FEATURES = listOf(
        Shape("M64 90Q79 102 94 90M126 90Q141 102 156 90", null, strokeW = 5f),
        Shape("M106 108Q110 114 116 108M90 134Q110 148 130 134", null, android.graphics.Color.parseColor("#A86B5B"), 5f),
    )

    /** Done, view box 84: navy disc with a white check. */
    val DISC_CHECK = Drawing(84f, 84f, listOf(
        Shape("M42 0A42 42 0 1 1 42 84A42 42 0 1 1 42 0Z", N, null),
        Shape("M23 43L37 57L62 29", null, Theme.WHITE, 9f),
    ))

    /** A day in This week, view box 60: full with a check, half full, crossed out, empty. */
    private const val DISC = "M30 4A26 26 0 1 1 30 56A26 26 0 1 1 30 4Z"
    private val MARKS = mapOf(
        DayMark.Mark.DONE to Drawing(60f, 60f, listOf(Shape(DISC, N, strokeW = 5f), Shape("M18 31L27 40L43 21", null, Theme.WHITE, 6f))),
        DayMark.Mark.PART to Drawing(60f, 60f, listOf(Shape(DISC, Theme.WHITE, null), Shape("M4 30A26 26 0 0 0 56 30Z", N, null), Shape(DISC, null, strokeW = 5f))),
        DayMark.Mark.MISSED to Drawing(60f, 60f, listOf(Shape(DISC, Theme.WHITE, strokeW = 5f), Shape("M13 47L47 13", null, strokeW = 5f))),
        DayMark.Mark.OPEN to Drawing(60f, 60f, listOf(Shape(DISC, Theme.WHITE, strokeW = 5f))),
    )

    fun mark(m: DayMark.Mark): Drawing = MARKS.getValue(m)

    /** Cloud, view box 64 x 48. Queued (no icon in the spec): a cloud with an up arrow. */
    private const val CLOUD = "M18 43A14 14 0 0 1 16 15A18 18 0 0 1 50 19A12 12 0 0 1 49 43Z"
    val CLOUD_SAVED = Drawing(64f, 48f, listOf(Shape(CLOUD, null, strokeW = 5f), Shape("M24 29L31 36L43 23", null, strokeW = 5f)))
    val CLOUD_FAILED = Drawing(64f, 48f, listOf(Shape(CLOUD, null, strokeW = 5f), Shape("M24 30H42", null, strokeW = 5f)))
    val CLOUD_QUEUED = Drawing(64f, 48f, listOf(Shape(CLOUD, null, strokeW = 5f), Shape("M33 37V23M27 28L33 22L39 28", null, strokeW = 5f)))
}
