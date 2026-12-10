package io.hermesh.android

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

/** The process: the core and the app's model live as long as it does, not as long as a window (docs/android-plan.md §5.1). */
class HermeshApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instanceOrNull = this
        io.hermesh.android.session.SessionAttachmentStore.cacheDir = cacheDir
        registerActivityLifecycleCallbacks(Activities)
        // In front or not is the process's, not a window's: rotating or a second window is no trip to the background.
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = AppModel.shared.foreground()
            override fun onStop(owner: LifecycleOwner) = AppModel.shared.background()
        })
    }

    // Memory is short: the decoded attachment thumbnails go (iOS: didReceiveMemoryWarning).
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            io.hermesh.android.session.SessionAttachmentStore.trim()
            io.hermesh.android.session.SessionImageStore.trim()
        }
    }

    companion object {
        @Volatile
        var instanceOrNull: HermeshApp? = null
            private set
        val instance: HermeshApp get() = instanceOrNull!!
    }
}
