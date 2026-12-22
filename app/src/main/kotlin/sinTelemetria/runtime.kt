@file:Suppress("unused", "UNUSED_PARAMETER")
package com.google.android.datatransport.runtime   // see api.kt

import android.content.Context
import com.google.android.datatransport.*

interface Destination
class TransportRuntime {
    fun newFactory(d: Destination): TransportFactory = object : TransportFactory {
        override fun <T> getTransport(name: String, type: Class<T>, e: Encoding, t: Transformer<T, ByteArray>) =
            object : Transport<T> { override fun send(e: Event<T>) {} }
    }
    companion object {
        private val it = TransportRuntime()
        @JvmStatic fun initialize(c: Context) {}
        @JvmStatic fun getInstance() = it
    }
}
