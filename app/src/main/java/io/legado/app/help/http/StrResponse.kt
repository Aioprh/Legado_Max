package io.legado.app.help.http

import android.util.Base64
import androidx.annotation.Keep
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Response.Builder
import okhttp3.ResponseBody

/**
 * An HTTP response.
 */
@Keep
@Suppress("unused", "MemberVisibilityCanBePrivate")
class StrResponse {
    var raw: Response
        private set
    var body: String? = null
        private set

    /**
     * 响应原始字节。仅当请求声明了二进制响应类型时才有值，
     * 文本响应为 null，避免无谓地复制一份内存。
     */
    var bytes: ByteArray? = null
        private set
    var errorBody: ResponseBody? = null
        private set
    var callTime = 0

    constructor(rawResponse: Response, body: String?) {
        this.raw = rawResponse
        this.body = body
    }

    constructor(rawResponse: Response, body: String?, bytes: ByteArray?) {
        this.raw = rawResponse
        this.body = body
        this.bytes = bytes
    }

    constructor(url: String, body: String?) {
        val request = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            Request.Builder().url("http://localhost/").build()
        }
        raw = Builder()
            .code(200)
            .message("OK")
            .protocol(Protocol.HTTP_1_1)
            .request(request)
            .build()
        this.body = body
    }

    constructor(rawResponse: Response, errorBody: ResponseBody?) {
        this.raw = rawResponse
        this.errorBody = errorBody
    }

    fun putCallTime(callTime: Int) {
        this.callTime = callTime
    }
    fun raw() = raw
    fun callTime() = callTime

    fun url(): String {
        raw.networkResponse?.let {
            return it.request.url.toString()
        }
        return raw.request.url.toString()
    }

    val url: String get() = url()

    fun body() = body

    /**
     * 响应原始字节，文本响应返回 null
     */
    fun bytes(): ByteArray? = bytes

    /**
     * 响应字节的 Base64 文本，无字节时返回 null
     */
    fun bodyBase64(): String? = bytes?.let { Base64.encodeToString(it, Base64.NO_WRAP) }

    /**
     * 响应字节的十六进制文本，无字节时返回 null
     */
    fun bodyHex(): String? = bytes?.let {
        val sb = StringBuilder(it.size * 2)
        it.forEach { b ->
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4]).append(HEX_CHARS[v and 0x0F])
        }
        sb.toString()
    }

    fun code(): Int {
        return raw.code
    }

    fun message(): String {
        return raw.message
    }

    fun headers(): Headers {
        return raw.headers
    }

    fun isSuccessful(): Boolean = raw.isSuccessful

    fun errorBody(): ResponseBody? {
        return errorBody
    }

    override fun toString(): String {
        return raw.toString()
    }

    private companion object {
        val HEX_CHARS = "0123456789abcdef".toCharArray()
    }

}