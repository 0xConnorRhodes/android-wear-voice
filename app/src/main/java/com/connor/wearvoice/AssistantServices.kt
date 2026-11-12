package com.connor.wearvoice

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

/**
 * Entry point for the system assist trigger (the recents-key long
 * press, once this app is selected as the default digital assistant).
 *
 * The Wear OS default-apps picker enumerates activities that handle
 * ACTION_ASSIST, so this activity is what gets the app listed there.
 * It adds no behavior of its own: MainActivity's onCreate already
 * starts the normal recording flow, so an assist launch is identical
 * to a complication tap.
 */
class AssistActivity : MainActivity()

/**
 * Phone-style assistant qualification. An app holds the assistant role
 * if it implements a VoiceInteractionService (this stack) OR handles
 * ACTION_ASSIST (AssistActivity above); shipping both keeps the app
 * eligible whichever surface a given Wear OS version enumerates.
 *
 * The service is not a voice UI. If the system ever starts a voice
 * interaction session with it, the session immediately forwards to
 * the recording flow and finishes, so there is exactly one way this
 * app responds to being invoked as the assistant: record.
 */
class WearVoiceInteractionService : VoiceInteractionService()

class WearVoiceSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        WearVoiceSession(this)
}

private class WearVoiceSession(
    private val service: WearVoiceSessionService,
) : VoiceInteractionSession(service) {

    override fun onShow(args: Bundle?, flags: Int) {
        super.onShow(args, flags)
        val intent = Intent(service, AssistActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        service.startActivity(intent)
        finish()
    }
}

/**
 * Declared so the voice interaction service config is complete. Wear
 * Voice does its own recording and sends audio to its server for
 * transcription, so it never asks the system for speech recognition;
 * this stub exists only because the assistant qualification template
 * names a recognition service. It reports no recognizer as available
 * by simply never being bound in practice (nothing requests it).
 */
class WearVoiceRecognitionService : RecognitionService() {
    override fun onStartListening(intent: Intent?, callback: Callback?) {
        callback?.error(android.speech.SpeechRecognizer.ERROR_SERVER)
    }

    override fun onCancel(callback: Callback?) {}

    override fun onStopListening(callback: Callback?) {}
}
