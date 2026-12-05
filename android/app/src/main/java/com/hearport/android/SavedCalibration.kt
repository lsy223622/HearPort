package com.hearport.android

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal class SavedCalibration(context: Context) {
    private val preferences = context.getSharedPreferences("calibration", Context.MODE_PRIVATE)

    fun save(result: CalibrationResult) {
        if (!result.complete || result.recommendations.none { it.canApply }) return
        val recommendations = JSONArray()
        result.recommendations.forEach { recommendation ->
            val item = JSONObject().put("profile", recommendation.profile).put("canApply", recommendation.canApply)
            recommendation.parameters?.let { p ->
                item.put("parameters", JSONObject().put("reliable", p.reliable).put("opus", p.format.opus)
                    .put("bitrate", p.format.bitrate).put("frames", p.format.frameCount)
                    .put("target", p.budget.target).put("maximum", p.budget.maximum).put("reserve", p.reserve))
            }
            recommendation.measurement?.let { m ->
                item.put("measurement", JSONObject().put("valid", m.valid).put("gapRatio", m.gapRatio)
                    .put("longestGap", m.longestGapMilliseconds).put("ageP95", m.ageP95Milliseconds)
                    .put("sampleCount", m.sampleCount))
            }
            recommendations.put(item)
        }
        val record = JSONObject().put("plan", result.planId).put("goal", result.goal)
            .put("maximum", result.maximum).put("recommendations", recommendations)
        preferences.edit().putString("lastResult", record.toString()).apply()
    }

    fun load(): CalibrationResult? = runCatching {
        val text = preferences.getString("lastResult", null) ?: return null
        val record = JSONObject(text)
        val saved = record.getJSONArray("recommendations")
        require(saved.length() in 1..3)
        val recommendations = List(saved.length()) { index ->
            val item = saved.getJSONObject(index)
            val parameters = item.optJSONObject("parameters")?.let { p ->
                val budget = CalibrationBudget(p.getInt("target"), p.getInt("maximum"))
                val reserve = p.getInt("reserve")
                require(budget.valid(reserve))
                AdaptiveParameters(p.getBoolean("reliable"),
                    CalibrationFormat(p.getBoolean("opus"), p.getInt("bitrate"), p.getInt("frames")), budget, reserve)
            }
            val measurement = item.optJSONObject("measurement")?.let { m ->
                CalibrationMeasurement(m.getBoolean("valid"), m.getDouble("gapRatio"), m.getDouble("longestGap"),
                    m.optDouble("ageP95").takeIf(Double::isFinite), m.getInt("sampleCount"))
            }
            CalibrationRecommendation(item.getInt("profile"), parameters, measurement,
                item.getBoolean("canApply") && parameters != null)
        }
        CalibrationResult(record.getInt("plan"), record.getInt("goal"), record.getInt("maximum"), true, recommendations)
    }.getOrNull()
}
