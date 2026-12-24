package com.tanuki.chat

import com.tanuki.web.TlsJsonSocket

internal interface RealtimeLink : AutoCloseable {
    fun open(credentials: RealtimeCredentials)
    fun send(text: String)
    fun ping()
    fun receive(): String
}

internal class RealtimeSocket : TlsJsonSocket(), RealtimeLink {
    override fun open(credentials: RealtimeCredentials) =
        openSecure(credentials.target, credentials.model, credentials.key)
}
