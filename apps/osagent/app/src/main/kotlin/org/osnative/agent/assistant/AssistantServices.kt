package org.osnative.agent.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import org.osnative.agent.ui.AgentActivity

class AgentVoiceInteractionService : VoiceInteractionService()

class AgentVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = AgentVoiceSession(this)
}

private class AgentVoiceSession(private val hostContext: Context) : VoiceInteractionSession(hostContext) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        startAssistantActivity(Intent(hostContext, AgentActivity::class.java)
            .setAction(Intent.ACTION_ASSIST)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }
}

/** Registration surface only; microphone audio is not sent to the remote model. */
class AgentRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback) = listener.error(SpeechRecognizer.ERROR_CLIENT)
    override fun onCancel(listener: Callback) = Unit
    override fun onStopListening(listener: Callback) = listener.error(SpeechRecognizer.ERROR_CLIENT)
    override fun onCheckRecognitionSupport(recognizerIntent: Intent, supportListener: SupportCallback) =
        supportListener.onError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
    override fun onTriggerModelDownload(recognizerIntent: Intent) = Unit
}
