package dev.caraalink.link

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.TelephonyManager

/**
 * The car keeps its own answer/hang-up buttons for its Bluetooth phone side and, while our
 * screen is showing, those presses go nowhere. The voice button is the one key the car hands us,
 * so during a call it stands in: answer while ringing, hang up during a call.
 */
class CallButton(private val context: Context) {

    enum class Action { ANSWER, HANG_UP, NONE }

    /**
     * Acts on the current call, if any. Anything but NONE means the press was used and the
     * assistant should not start. Real phone calls go through TelecomManager; internet calls
     * (Telegram, WhatsApp) through their call notification's buttons.
     */
    @SuppressLint("MissingPermission") // checked in canControlCalls()
    fun handle(): Action {
        val telecom = if (canControlCalls()) context.getSystemService(TelecomManager::class.java) else null
        @Suppress("DEPRECATION") // still answers for the default SIM, which is all a car call needs
        val ringing = telecom != null &&
            context.getSystemService(TelephonyManager::class.java)?.callState == TelephonyManager.CALL_STATE_RINGING
        // isInManagedCall, not isInCall: the latter also counts self-managed app calls, which endCall() can't end.
        val inPhoneCall = telecom?.isInManagedCall == true
        val action = decide(ringing = ringing, inCall = inPhoneCall)
        when (action) {
            Action.ANSWER -> telecom?.acceptRingingCall()
            Action.HANG_UP -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                @Suppress("DEPRECATION")
                telecom?.endCall()
            }
            Action.NONE -> return AppCallListener.active?.pressCallButton() ?: Action.NONE
        }
        return action
    }

    private fun canControlCalls(): Boolean =
        granted(Manifest.permission.READ_PHONE_STATE) && granted(Manifest.permission.ANSWER_PHONE_CALLS)

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    companion object {
        /** isInCall is also true while ringing, so ringing wins. */
        fun decide(ringing: Boolean, inCall: Boolean): Action = when {
            ringing -> Action.ANSWER
            inCall -> Action.HANG_UP
            else -> Action.NONE
        }
    }
}
