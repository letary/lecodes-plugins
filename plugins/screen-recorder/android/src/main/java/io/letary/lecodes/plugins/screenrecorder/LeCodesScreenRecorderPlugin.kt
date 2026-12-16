//
//  LeCodesScreenRecorderPlugin.kt — lecodes-plugins/screen-recorder
//
//  The "screenRecorder" service: the screen to a video file (MediaProjection). A plugin and not part
//  of the SDK so that only the apps that install it carry the foreground service and its permission.
//

package io.letary.lecodes.plugins.screenrecorder

import android.content.Context
import io.letary.lecodes.LecodesEngine

object LeCodesScreenRecorderPlugin {

    const val PLUGIN_ID = "screen-recorder"

    fun register(engine: LecodesEngine, context: Context) {
        val appContext = context.applicationContext
        ScreenRecorderChannel.register(engine) { _, events -> ScreenRecorderService(engine, appContext, events) }
    }
}
