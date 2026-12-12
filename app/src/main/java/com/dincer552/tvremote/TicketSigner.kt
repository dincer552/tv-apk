package com.dincer552.tvremote

import android.content.Context
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

object TicketSigner {
    fun headers(
        context: Context,
        deviceId: String,
        method: String,
        pathAndQuery: String,
        bodyBytes: ByteArray
    ): Map<String, String> {
        val timestamp = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()).toString()
        val nonce = UUID.randomUUID().toString()
        val digest = MessageDigest.getInstance("SHA-256").digest(bodyBytes)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
        val canonical = buildString {
            append(method.uppercase()).append('\n')
            append(pathAndQuery).append('\n')
            append(timestamp).append('\n')
            append(nonce).append('\n')
            append(digest)
        }
        return mapOf(
            "X-Device-ID" to deviceId,
            "X-Device-Timestamp" to timestamp,
            "X-Device-Nonce" to nonce,
            "X-Device-Signature" to TicketDeviceKeys.sign(context, canonical)
        )
    }
}
