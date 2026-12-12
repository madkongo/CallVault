package com.baba.callvault.system.updates

import android.content.Context

/** Calls [onChange] when the default network changes (#563). Stub. */
class UpdateNetworkWatch(private val context: Context, private val onChange: () -> Unit) {
    fun start() {}
    fun stop() {}
}
