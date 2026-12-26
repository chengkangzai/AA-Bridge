package dev.caraalink.link

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.os.Build
import android.service.notification.NotificationListenerService

/**
 * Internet calls (Telegram, WhatsApp, ...) never reach Android's phone system or the car's
 * Bluetooth hands-free link, so neither the steering buttons nor TelecomManager can answer them.
 * What they do have is a call notification with Answer / Decline / Hang up buttons; this listener
 * finds that notification so the voice button can press the right one.
 *
 * Needs "Notification access" for AA Bridge, which the user switches on in system settings.
 */
class AppCallListener : NotificationListenerService() {

    override fun onListenerConnected() {
        active = this
    }

    override fun onListenerDisconnected() {
        if (active === this) active = null
    }

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    /** Presses Answer on a ringing app call, or Hang up / Decline on an active one. */
    fun pressCallButton(): CallButton.Action {
        val calls = try {
            activeNotifications.orEmpty()
        } catch (e: SecurityException) {
            return CallButton.Action.NONE
        }.filter { it.notification.category == Notification.CATEGORY_CALL && it.packageName !in PHONE_PACKAGES }

        for (sbn in calls) {
            val actions = sbn.notification.actions ?: continue
            val pick = pickCallAction(actions.map { it.title?.toString().orEmpty() }) ?: continue
            send(actions[pick.second].actionIntent ?: continue)
            lastPressed = "${sbn.packageName}: ${actions[pick.second].title}"
            return pick.first
        }
        return CallButton.Action.NONE
    }

    private fun send(intent: PendingIntent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Some apps answer by opening their call screen; let that start from the background.
            val options = ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
            intent.send(this, 0, null, null, null, null, options.toBundle())
        } else {
            intent.send()
        }
    }

    companion object {
        @Volatile var active: AppCallListener? = null
            private set

        /** For the log: which app and button the last press went to. */
        @Volatile var lastPressed: String? = null
            private set

        /** Real SIM calls are handled through TelecomManager, not their notification. */
        private val PHONE_PACKAGES = setOf(
            "com.android.server.telecom",
            "com.android.incallui",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.android.phone",
        )

        private val ANSWER_WORDS = listOf("answer", "accept", "pick up", "接听", "接聽", "jawab", "terima")
        private val HANG_UP_WORDS = listOf(
            "hang up", "end call", "end", "decline", "reject", "挂断", "掛斷", "拒绝", "拒絕", "tamat", "tolak",
        )

        /**
         * Picks the button to press from a call notification's action titles: Answer if there is
         * one (the call is ringing), otherwise Hang up / Decline. Returns the action and its index.
         */
        fun pickCallAction(titles: List<String>): Pair<CallButton.Action, Int>? {
            val lower = titles.map { it.trim().lowercase() }
            lower.indexOfFirst { t -> ANSWER_WORDS.any { matches(t, it) } }
                .takeIf { it >= 0 }?.let { return CallButton.Action.ANSWER to it }
            lower.indexOfFirst { t -> HANG_UP_WORDS.any { matches(t, it) } }
                .takeIf { it >= 0 }?.let { return CallButton.Action.HANG_UP to it }
            return null
        }

        /** Whole-word match for Latin words ("end" must not hit "send"); substring for CJK. */
        private fun matches(title: String, word: String): Boolean =
            if (word.first().code < 0x80) Regex("(^|\\W)${Regex.escape(word)}(\\W|$)").containsMatchIn(title)
            else title.contains(word)
    }
}
