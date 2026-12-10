package com.agentenv.app.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable

object UiTheme {
    val BG = Color.parseColor("#0D0F14")
    val SURFACE = Color.parseColor("#161A23")
    val SURFACE_ALT = Color.parseColor("#1E2430")
    val BORDER = Color.parseColor("#2B3242")
    val USER_BUBBLE = Color.parseColor("#2563EB")
    val AGENT_BUBBLE = Color.parseColor("#1F2430")
    val TEXT_PRIMARY = Color.parseColor("#F3F4F6")
    val TEXT_SECONDARY = Color.parseColor("#9CA3AF")
    val ACCENT = Color.parseColor("#3B82F6")
    val DANGER = Color.parseColor("#EF4444")
    val SUCCESS = Color.parseColor("#22C55E")
    val WARN = Color.parseColor("#F59E0B")
    val TERMINAL_BG = Color.parseColor("#080A0F")

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun roundedBox(
        context: Context,
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null,
        strokeDp: Int = 1,
    ): GradientDrawable = GradientDrawable().apply {
        setColor(fillColor)
        cornerRadius = dp(context, radiusDp).toFloat()
        if (strokeColor != null) {
            setStroke(dp(context, strokeDp), strokeColor)
        }
    }
}
