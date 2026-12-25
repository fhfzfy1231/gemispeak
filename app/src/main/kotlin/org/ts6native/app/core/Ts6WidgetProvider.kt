package org.ts6native.app.core

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import org.ts6native.app.R
import org.ts6native.app.ui.MainActivity

/**
 * 桌面 2×2 小组件：
 * - 未连接时：一键快速连接上次连接的服务器；
 * - 已连接时：显示当前服务器 + 谁在说话 + 开关麦克风 / 开关音频输出 / 切换输出模式。
 */
class Ts6WidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            manager.updateAppWidget(id, buildRemoteViews(context))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val client = RealTsClient.currentInstance
        when (intent.action) {
            ACTION_TOGGLE_MIC -> {
                if (client != null && client.isConnected) {
                    val next = !WidgetState.micMuted
                    client.setMuted(next)
                    WidgetState.micMuted = next
                    onControlCallback?.invoke()
                }
                refreshAll(context)
            }
            ACTION_TOGGLE_OUTPUT -> {
                if (client != null && client.isConnected) {
                    val next = !WidgetState.outputMuted
                    client.setOutputMuted(next)
                    WidgetState.outputMuted = next
                    onControlCallback?.invoke()
                }
                refreshAll(context)
            }
            ACTION_CYCLE_ROUTE -> {
                if (client != null && client.isConnected) {
                    val routes = client.availableRoutes()
                    val idx = routes.indexOf(client.currentRoute())
                    val next = routes[(idx + 1) % routes.size]
                    client.setRoute(next)
                    WidgetState.routeLabel = next.label
                    onControlCallback?.invoke()
                }
                refreshAll(context)
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE_MIC = "com.gemispeak.WIDGET_TOGGLE_MIC"
        const val ACTION_TOGGLE_OUTPUT = "com.gemispeak.WIDGET_TOGGLE_OUTPUT"
        const val ACTION_CYCLE_ROUTE = "com.gemispeak.WIDGET_CYCLE_ROUTE"
        const val EXTRA_AUTO_CONNECT = "extra_auto_connect"

        @Volatile
        var onControlCallback: (() -> Unit)? = null

        fun refreshAll(context: Context) {
            runCatching {
                val mgr = AppWidgetManager.getInstance(context)
                val ids = mgr.getAppWidgetIds(ComponentName(context, Ts6WidgetProvider::class.java))
                if (ids.isEmpty()) return
                val views = buildRemoteViews(context)
                for (id in ids) {
                    mgr.updateAppWidget(id, views)
                }
            }
        }

        private fun buildRemoteViews(context: Context): RemoteViews {
            val rv = RemoteViews(context.packageName, R.layout.widget_ts6)
            val prefs = context.getSharedPreferences("ts6_prefs", Context.MODE_PRIVATE)
            val lastHost = prefs.getString("host", "").orEmpty().ifBlank { "未配置服务器" }
            val connected = WidgetState.connected

            val openIntent = Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_MAIN
                addCategory(Intent.CATEGORY_LAUNCHER)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                100,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            rv.setOnClickPendingIntent(R.id.widget_root, openPi)

            if (!connected) {
                rv.setTextViewText(R.id.widget_title, "GemiSpeak · 未连接")
                rv.setTextViewText(R.id.widget_talking, "上次：$lastHost")
                rv.setViewVisibility(R.id.widget_connect_btn, View.VISIBLE)
                rv.setViewVisibility(R.id.widget_controls_row, View.GONE)

                val quickIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    putExtra(EXTRA_AUTO_CONNECT, true)
                }
                val quickPi = PendingIntent.getActivity(
                    context,
                    101,
                    quickIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                rv.setOnClickPendingIntent(R.id.widget_connect_btn, quickPi)
            } else {
                rv.setTextViewText(R.id.widget_title, "GemiSpeak · ${WidgetState.serverHost.ifBlank { lastHost }}")
                rv.setTextViewText(R.id.widget_talking, WidgetState.talkingSummary)
                rv.setViewVisibility(R.id.widget_connect_btn, View.GONE)
                rv.setViewVisibility(R.id.widget_controls_row, View.VISIBLE)

                rv.setTextViewText(R.id.widget_btn_mic, if (WidgetState.micMuted) "开麦" else "闭麦")
                rv.setTextViewText(R.id.widget_btn_out, if (WidgetState.outputMuted) "开音" else "闭耳")
                rv.setTextViewText(R.id.widget_btn_route, WidgetState.routeLabel)

                rv.setOnClickPendingIntent(R.id.widget_btn_mic, actionPi(context, ACTION_TOGGLE_MIC, 201))
                rv.setOnClickPendingIntent(R.id.widget_btn_out, actionPi(context, ACTION_TOGGLE_OUTPUT, 202))
                rv.setOnClickPendingIntent(R.id.widget_btn_route, actionPi(context, ACTION_CYCLE_ROUTE, 203))
            }
            return rv
        }

        private fun actionPi(context: Context, action: String, reqCode: Int): PendingIntent {
            val intent = Intent(context, Ts6WidgetProvider::class.java).apply { this.action = action }
            return PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}

/** 供通知栏与桌面小组件共享的轻量运行时状态快照。 */
object WidgetState {
    @Volatile
    var connected: Boolean = false

    @Volatile
    var serverHost: String = ""

    @Volatile
    var talkingSummary: String = "无人说话"

    @Volatile
    var micMuted: Boolean = false

    @Volatile
    var outputMuted: Boolean = false

    @Volatile
    var routeLabel: String = "扬声器"
}
