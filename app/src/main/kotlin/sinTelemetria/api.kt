// MediaPipe reports usage statistics to Google through com.google.android.datatransport. That library is excluded
// (app/build.gradle.kts) and these empty classes stand in for the few names MediaPipe calls: nothing is collected or sent.
@file:Suppress("unused", "UNUSED_PARAMETER")
package com.google.android.datatransport

abstract class Event<T> { companion object { @JvmStatic fun <T> ofData(data: T): Event<T> = object : Event<T>() {} } }
class Encoding private constructor() { companion object { @JvmStatic fun of(name: String) = Encoding() } }
interface Transformer<T, U> { fun apply(t: T): U }
interface Transport<T> { fun send(e: Event<T>) }
interface TransportFactory { fun <T> getTransport(name: String, type: Class<T>, e: Encoding, t: Transformer<T, ByteArray>): Transport<T> }
