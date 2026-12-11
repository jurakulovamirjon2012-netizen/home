package com.amirjon.smarthome

import android.app.Application
import com.amirjon.callcore.CallController
import com.amirjon.callcore.SignalingListenerService

/** Holds objects that must outlive a single screen (the music player keeps playing when the activity is recreated). */
class SmartHomeApp : Application() {

    val prefs: Prefs by lazy { Prefs(this) }
    val music: MusicController by lazy { MusicController(this, prefs) }
    val memory: MemoryStore by lazy { MemoryStore(this) }
    val conversations: ConversationStore by lazy { ConversationStore(this) }

    override fun onCreate() {
        super.onCreate()
        ReadingsStore.init(this)
        // Internet calling (WebRTC + Firebase): only phonebook contacts may ring this phone.
        CallController.init(this, MainCallHost(this))
        SignalingListenerService.sync(this)
    }
}
