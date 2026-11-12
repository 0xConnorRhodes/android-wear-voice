package com.connor.wearvoice

import android.app.PendingIntent
import android.content.Intent
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService

/**
 * The v1 entry point: a SHORT_TEXT complication whose tap action opens
 * MainActivity, which starts recording immediately.
 */
class VoiceComplicationService : SuspendingComplicationDataSourceService() {

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData {
        return buildData()
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData {
        return buildData()
    }

    private fun buildData(): ComplicationData {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val tapAction = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return ShortTextComplicationData.Builder(
            text = PlainComplicationText.Builder("Voice").build(),
            contentDescription = PlainComplicationText
                .Builder("Record a voice command")
                .build()
        )
            .setMonochromaticImage(
                MonochromaticImage.Builder(
                    android.graphics.drawable.Icon.createWithResource(
                        this, R.drawable.ic_mic
                    )
                ).build()
            )
            .setTapAction(tapAction)
            .build()
    }
}
