package app.ti

import android.graphics.PointF
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Target face layout in normalized frame coordinates (frame is 3:4 portrait, mirrored like the preview).
 * Calibrated with ML Kit on the reference photo (same detector as the live check).
 */
object FaceTemplate {
    // Eye centers from ML Kit landmarks (0.3888,0.3948) / (0.6104,0.3997), leveled to their mean height.
    val EYE_L = PointF(0.3888f, 0.3973f)
    val EYE_R = PointF(0.6104f, 0.3973f)

    // Measured with ML Kit (ACCURATE, contours) on assets/reference.jpg, normalized to the 3:4 frame.
    val OVAL = floatArrayOf(0.5123f, 0.2380f, 0.5531f, 0.2398f, 0.6259f, 0.2491f, 0.6716f, 0.2648f, 0.7012f, 0.2926f, 0.7222f, 0.3250f, 0.7309f, 0.3602f, 0.7321f, 0.4037f, 0.7321f, 0.4491f, 0.7272f, 0.4944f, 0.7160f, 0.5407f, 0.6988f, 0.5880f, 0.6753f, 0.6287f, 0.6519f, 0.6583f, 0.6247f, 0.6861f, 0.6000f, 0.7065f, 0.5716f, 0.7222f, 0.5321f, 0.7343f, 0.4988f, 0.7380f, 0.4642f, 0.7343f, 0.4185f, 0.7231f, 0.3852f, 0.7074f, 0.3543f, 0.6870f, 0.3210f, 0.6574f, 0.2914f, 0.6259f, 0.2630f, 0.5796f, 0.2469f, 0.5296f, 0.2383f, 0.4815f, 0.2358f, 0.4370f, 0.2383f, 0.3935f, 0.2444f, 0.3519f, 0.2593f, 0.3167f, 0.2926f, 0.2852f, 0.3321f, 0.2583f, 0.3889f, 0.2444f, 0.4691f, 0.2380f)
    val EYE_L_CONTOUR = floatArrayOf(0.3395f, 0.3935f, 0.3444f, 0.3917f, 0.3519f, 0.3889f, 0.3642f, 0.3843f, 0.3840f, 0.3815f, 0.4037f, 0.3824f, 0.4235f, 0.3870f, 0.4358f, 0.3944f, 0.4407f, 0.3991f, 0.4370f, 0.4000f, 0.4272f, 0.4019f, 0.4099f, 0.4046f, 0.3926f, 0.4056f, 0.3728f, 0.4046f, 0.3593f, 0.4019f, 0.3481f, 0.3981f)
    val EYE_R_CONTOUR = floatArrayOf(0.5679f, 0.4000f, 0.5741f, 0.3954f, 0.5864f, 0.3889f, 0.6037f, 0.3843f, 0.6222f, 0.3843f, 0.6407f, 0.3870f, 0.6519f, 0.3917f, 0.6580f, 0.3944f, 0.6617f, 0.3963f, 0.6543f, 0.4009f, 0.6457f, 0.4037f, 0.6333f, 0.4065f, 0.6148f, 0.4074f, 0.5975f, 0.4056f, 0.5827f, 0.4028f, 0.5728f, 0.4009f)
    val NOSE_BRIDGE = floatArrayOf(0.5111f, 0.3870f, 0.5160f, 0.5361f)
    val NOSE_BOTTOM = floatArrayOf(0.4383f, 0.5444f, 0.5099f, 0.5537f, 0.5741f, 0.5454f)
    val UPPER_LIP_TOP = floatArrayOf(0.4074f, 0.6204f, 0.4148f, 0.6157f, 0.4309f, 0.6111f, 0.4494f, 0.6056f, 0.4802f, 0.6009f, 0.5086f, 0.6056f, 0.5358f, 0.6019f, 0.5617f, 0.6065f, 0.5765f, 0.6130f, 0.5889f, 0.6176f, 0.5951f, 0.6231f)
    val LOWER_LIP_BOTTOM = floatArrayOf(0.5864f, 0.6296f, 0.5741f, 0.6370f, 0.5556f, 0.6463f, 0.5333f, 0.6537f, 0.5049f, 0.6556f, 0.4765f, 0.6537f, 0.4519f, 0.6454f, 0.4309f, 0.6352f, 0.4160f, 0.6278f)
    val EARS = floatArrayOf(0.2393f, 0.4575f, 0.7449f, 0.4712f)
    val EYE_DIST = EYE_R.x - EYE_L.x

    const val SCALE_TOL = 0.04f
    const val POS_TOL = 0.02f
    const val ROLL_TOL = 4f

    // Head pose of the reference photo (ML Kit, measured on the mirrored image).
    // Without these checks eyes can match while the head is turned ~5°, and the oval/ears drift.
    const val YAW_REF = 0f
    const val YAW_TOL = 3f
    const val PITCH_REF = -3.7f
    const val PITCH_TOL = 4f

    data class Status(val aligned: Boolean, val hint: String)

    /**
     * eyes: normalized, sorted left-to-right on screen.
     * yaw: as in the mirrored (screen) image — negative means the nose points to the screen's left.
     * pitch: positive = looking up.
     */
    fun evaluate(eyeL: PointF, eyeR: PointF, roll: Float, yaw: Float, pitch: Float): Status {
        val scale = hypot(eyeR.x - eyeL.x, eyeR.y - eyeL.y) / EYE_DIST
        val dx = (eyeL.x + eyeR.x) / 2f - (EYE_L.x + EYE_R.x) / 2f
        val dy = (eyeL.y + eyeR.y) / 2f - EYE_L.y
        val hints = mutableListOf<String>()
        if (scale < 1 - SCALE_TOL) hints += "ближе"
        if (scale > 1 + SCALE_TOL) hints += "дальше"
        if (dx < -POS_TOL) hints += "→"
        if (dx > POS_TOL) hints += "←"
        if (dy > POS_TOL) hints += "↑"
        if (dy < -POS_TOL) hints += "↓"
        if (abs(roll) > ROLL_TOL) hints += "не наклоняй голову"
        if (yaw < YAW_REF - YAW_TOL) hints += "нос →"
        if (yaw > YAW_REF + YAW_TOL) hints += "нос ←"
        if (pitch < PITCH_REF - PITCH_TOL) hints += "подбородок ↑"
        if (pitch > PITCH_REF + PITCH_TOL) hints += "подбородок ↓"
        return if (hints.isEmpty()) Status(true, "✓ совмещено") else Status(false, hints.joinToString("  "))
    }
}
