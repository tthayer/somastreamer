package io.github.tthayer.somastreamer

import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.audio.DefaultLightAudio
import com.thelightphone.sdk.audio.LightAudio

/**
 * A screen that holds the detached player's handle only while the app is in
 * front: attached on show, detached on app pause. Detaching does not stop
 * playback — the SDK service owns the stream — so the radio keeps playing when
 * the tool is backgrounded, and [RadioPlayer.attach] reconnects on return.
 *
 * The handle must not outlive the Activity that created its controller. Android
 * may destroy a backgrounded Activity while the media service keeps the process
 * alive; the framework then forgets the controller's service binding, and
 * releasing it later crashes with "Service not registered".
 */
abstract class SomaScreen<VM : LightViewModel<Unit>>(
    sealedActivity: SealedLightActivity,
) : LightScreen<Unit, VM>(sealedActivity) {

    private val audio: LightAudio = DefaultLightAudio(sealedActivity)

    override fun willShow() {
        super.willShow()
        RadioPlayer.attach(audio, lightContext.dataStore)
    }

    override fun onAppPause() {
        super.onAppPause()
        RadioPlayer.detach()
    }
}
