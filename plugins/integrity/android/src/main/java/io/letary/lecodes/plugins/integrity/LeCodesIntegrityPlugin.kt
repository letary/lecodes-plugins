//
//  LeCodesIntegrityPlugin.kt — lecodes-plugins/integrity
//
//  The "integrity" registerService plugin — backs the SDK `Integrity` global. A plugin and not part
//  of the SDK so that only the apps that install it carry Play Integrity's library — and so that a
//  host decides whether the app it runs may sign at all: the LeCodes viewer uses IntegrityKey for
//  its own key and does not register the service.
//

package io.letary.lecodes.plugins.integrity

import android.content.Context
import io.letary.lecodes.LecodesEngine

object LeCodesIntegrityPlugin {

    const val PLUGIN_ID = "integrity"

    fun register(engine: LecodesEngine, context: Context) {
        val appContext = context.applicationContext
        IntegrityChannel.register(engine) { _, _ -> IntegrityService(appContext) }
    }
}
