package com.focuslens

import android.content.Context
import org.json.JSONArray
import java.util.Calendar
import kotlin.math.exp

/**
 * On-device model of "you should stop scrolling now". It is logistic regression, the same kind
 * of model as the Coach, and it runs only on this phone. Nothing is uploaded.
 *
 * Inputs for one moment of scrolling (each scaled roughly 0 to 2):
 *   streak: minutes of continuous scrolling in this app, over 30
 *   reels: reels watched today, over 40
 *   minutes today: minutes in this app today, over 120
 *   late: 1 between 22:00 and 05:00
 *   breaks: breaks already taken today in this app, over 4
 *
 * It starts from prior weights that already block a long, late-night run quickly. Then it learns
 * from your answers to the nudges: if you leave the app within a minute of a nudge, that nudge
 * was right; if you stay past a minute, it was not. After enough answers it refits to you.
 *
 * Two levels: a nudge at [NUDGE_AT] and a break at [BREAK_AT]. Breaks are not learned from,
 * because they are forced and you cannot answer them.
 */
object DoomScrollModel {
    const val NUDGE_AT = 0.5
    const val BREAK_AT = 0.8
    /** Minimum scrolling run before a break, so a short burst never triggers one. */
    const val MIN_RUN_MIN = 5L

    private const val PREFS = "focus"
    private const val K_ENABLED = "ds_enabled"
    private const val K_FITTED = "ds_fitted"
    private const val K_SAMPLES = "ds_samples"
    private const val K_PENDING = "ds_pending"
    private const val K_PENDING_AT = "ds_pending_at"
    private const val K_PENDING_PKG = "ds_pending_pkg"
    private const val MAX_SAMPLES = 300
    private const val MIN_SAMPLES = 15
    private const val ANSWER_WINDOW_MS = 60_000L
    private const val EPOCHS = 300
    private const val LEARNING_RATE = 0.2
    /** Pulls the fitted weights back toward the prior, so a few answers cannot swing it wildly. */
    private const val PRIOR_PULL = 0.05

    /** Bias, streak, reels, minutes today, late, breaks. */
    private val PRIOR = doubleArrayOf(-3.0, 4.0, 1.0, 1.0, 0.8, -0.5)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(K_ENABLED, true)

    fun setEnabled(context: Context, on: Boolean) = prefs(context).edit().putBoolean(K_ENABLED, on).apply()

    fun features(streakMin: Long, reels: Int, minutesToday: Long, lateNight: Boolean, breaksToday: Int): DoubleArray =
        doubleArrayOf(
            1.0,
            (streakMin / 30.0).coerceAtMost(2.0),
            (reels / 40.0).coerceAtMost(2.0),
            (minutesToday / 120.0).coerceAtMost(2.0),
            if (lateNight) 1.0 else 0.0,
            (breaksToday / 4.0).coerceAtMost(2.0)
        )

    fun isLateNight(nowMs: Long): Boolean {
        val hour = Calendar.getInstance().apply { timeInMillis = nowMs }.get(Calendar.HOUR_OF_DAY)
        return hour >= 22 || hour < 5
    }

    fun weights(context: Context): DoubleArray = parse(prefs(context).getString(K_FITTED, null)) ?: PRIOR.copyOf()

    fun risk(context: Context, x: DoubleArray): Double = risk(weights(context), x)

    fun risk(w: DoubleArray, x: DoubleArray): Double = sigmoid(dot(w, x))

    /** Called when a nudge is shown. The next app change answers it. */
    fun nudgeShown(context: Context, x: DoubleArray, pkg: String, now: Long) {
        prefs(context).edit()
            .putString(K_PENDING, x.joinToString(","))
            .putLong(K_PENDING_AT, now)
            .putString(K_PENDING_PKG, pkg)
            .apply()
    }

    /**
     * Called on every window change. Labels the last nudge:
     *  - left the app within a minute: the nudge was right (label 1)
     *  - still in the app after a minute: the nudge was not needed (label 0)
     * Changes to our own screens and to the keyboard do not count as leaving.
     */
    fun windowChanged(context: Context, pkg: String?, now: Long) {
        val sp = prefs(context)
        val pending = sp.getString(K_PENDING, null) ?: return
        if (pkg == null || pkg == context.packageName || pkg == "com.android.systemui" || pkg.contains("inputmethod")) return
        val at = sp.getLong(K_PENDING_AT, 0L)
        val nudgedPkg = sp.getString(K_PENDING_PKG, "") ?: ""
        val age = now - at
        val label = when {
            pkg != nudgedPkg && age <= ANSWER_WINDOW_MS -> 1.0
            age > ANSWER_WINDOW_MS -> 0.0
            else -> return
        }
        val x = parse(pending) ?: PRIOR.copyOf()
        val samples = loadSamples(sp.getString(K_SAMPLES, null))
        samples.add(x to label)
        while (samples.size > MAX_SAMPLES) samples.removeAt(0)
        val editor = sp.edit()
            .remove(K_PENDING).remove(K_PENDING_AT).remove(K_PENDING_PKG)
            .putString(K_SAMPLES, saveSamples(samples))
        if (samples.size >= MIN_SAMPLES) {
            editor.putString(K_FITTED, fit(samples).joinToString(","))
        }
        editor.apply()
    }

    /** How many nudges you have answered, for showing how much the model has learned. */
    fun answeredCount(context: Context): Int = loadSamples(prefs(context).getString(K_SAMPLES, null)).size

    /** Logistic regression from the prior, with a small pull back toward it. */
    fun fit(samples: List<Pair<DoubleArray, Double>>): DoubleArray {
        val w = PRIOR.copyOf()
        val n = samples.size.toDouble()
        repeat(EPOCHS) {
            val grad = DoubleArray(w.size)
            for ((x, y) in samples) {
                val err = sigmoid(dot(w, x)) - y
                for (j in w.indices) grad[j] += err * x[j]
            }
            for (j in w.indices) {
                val g = grad[j] / n + PRIOR_PULL * (w[j] - PRIOR[j])
                w[j] -= LEARNING_RATE * g
            }
        }
        return w
    }

    private fun loadSamples(s: String?): MutableList<Pair<DoubleArray, Double>> {
        val out = ArrayList<Pair<DoubleArray, Double>>()
        try {
            val arr = JSONArray(s ?: return out)
            for (i in 0 until arr.length()) {
                val row = arr.getJSONArray(i)
                val x = DoubleArray(row.length() - 1) { row.getDouble(it) }
                out.add(x to row.getDouble(row.length() - 1))
            }
        } catch (e: Exception) {
            // A damaged history starts again from the prior.
        }
        return out
    }

    private fun saveSamples(samples: List<Pair<DoubleArray, Double>>): String {
        val arr = JSONArray()
        for ((x, y) in samples) {
            val row = JSONArray()
            x.forEach { row.put(it) }
            row.put(y)
            arr.put(row)
        }
        return arr.toString()
    }

    private fun parse(s: String?): DoubleArray? = try {
        s?.split(",")?.map { it.toDouble() }?.toDoubleArray()?.takeIf { it.size == PRIOR.size }
    } catch (e: Exception) {
        null
    }

    private fun dot(a: DoubleArray, b: DoubleArray): Double {
        var s = 0.0
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    private fun sigmoid(z: Double): Double = 1.0 / (1.0 + exp(-z))
}
