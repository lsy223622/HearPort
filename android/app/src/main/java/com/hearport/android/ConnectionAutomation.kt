package com.hearport.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import java.net.URI
import org.json.JSONObject

internal sealed interface ConnectionAction {
    data class Connect(val route: RouteMode) : ConnectionAction
    data object Disconnect : ConnectionAction
    data object Status : ConnectionAction
    data object Mark : ConnectionAction

    companion object {
        fun parse(value: String): ConnectionAction? {
            val uri = runCatching { URI(value) }.getOrNull() ?: return null
            if (uri.scheme != "hearport" || !uri.rawPath.isNullOrEmpty() || uri.rawFragment != null) return null
            return when (uri.rawAuthority) {
                "connect" -> when (uri.rawQuery) {
                    null, "route=automatic" -> Connect(RouteMode.Automatic)
                    "route=network" -> Connect(RouteMode.Network)
                    "route=usb" -> Connect(RouteMode.Usb)
                    else -> null
                }
                "disconnect" -> Disconnect.takeIf { uri.rawQuery == null }
                "status" -> Status.takeIf { uri.rawQuery == null }
                "mark" -> Mark.takeIf { uri.rawQuery == null }
                else -> null
            }
        }
    }
}

class AutomationResultActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = PlaybackService.status.value
        val result = when (intent.action) {
            "com.hearport.android.READ_STATUS" -> JSONObject().put("playing", status.phase == PlaybackPhase.Playing)
                .put("phase", status.phase.name.lowercase()).put("route", status.path?.name?.lowercase() ?: JSONObject.NULL)
            "com.hearport.android.RECORD_TRIGGER" -> {
                HearPortDiagnostics.get(this).record(DiagnosticEvent.AutomationMarker)
                JSONObject().put("recorded", true)
            }
            else -> null
        }
        if (result != null) setResult(RESULT_OK, Intent().putExtra("result", result.toString()))
        finish()
    }
}
