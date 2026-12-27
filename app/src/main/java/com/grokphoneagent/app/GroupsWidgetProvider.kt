package com.grokphoneagent.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.grokphoneagent.R

/**
 * "Saarthi Groups" home-screen widget (Step 7.2 WITHOUT launcher).
 * The user places it manually on the vivo Home (long-press empty
 * Home > Widgets > Saarthi Phone Agent > Saarthi Groups); tapping
 * opens the in-app group pages directly. Saarthi never replaces
 * the vivo system launcher.
 */
class GroupsWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (appWidgetId in appWidgetIds) {
            appWidgetManager.updateAppWidget(
                appWidgetId, buildViews(context)
            )
        }
    }

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(
            context.packageName, R.layout.widget_saarthi_groups
        )
        val intent = Intent(context, LauncherActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        views.setOnClickPendingIntent(R.id.widget_root, pendingIntent)
        return views
    }
}
