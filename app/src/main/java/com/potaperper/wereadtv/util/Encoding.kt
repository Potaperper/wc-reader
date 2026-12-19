package com.potaperper.wereadtv.util

import android.util.Base64
import java.security.MessageDigest

object Encoding {
    fun md5(raw: String): String =
        MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8)).toHex()

    fun sha256(raw: String): String =
        MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8)).toHex()

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }

    /** 与 Node Buffer.from(input, "base64") 类似的宽松解码（忽略非法字符） */
    fun base64Decode(input: String): String {
        // 只留标准 base64 字母表（原先 java.util.Base64 的 MIME 解码器会忽略其它字符）
        val rawCleaned = input.filter {
            it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/'
        }
        // len % 4 == 1 是非法 base64 长度，丢弃尾部孤立字符避免 decode 抛异常
        val cleaned = if (rawCleaned.length % 4 == 1) rawCleaned.dropLast(1) else rawCleaned
        if (cleaned.isEmpty()) return ""
        val bytes = try {
            // android.util.Base64 要求补全 '='；java.util.Base64 的 MIME 解码器允许缺省
            val pad = (4 - cleaned.length % 4) % 4
            Base64.decode(cleaned + "=".repeat(pad), Base64.NO_WRAP)
        } catch (e: Exception) {
            return ""
        }
        return String(bytes, Charsets.UTF_8)
    }

    fun base64Encode(input: ByteArray): String =
        Base64.encodeToString(input, Base64.NO_WRAP)

    /**
     * 精确复刻 JS encodeURIComponent：
     * 不转义 A-Z a-z 0-9 - _ . ! ~ * ' ( )
     */
    fun encodeURIComponent(s: String): String {
        val safe = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()"
        val bytes = s.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = (b.toInt() and 0xFF).toChar()
            if (c in safe) {
                sb.append(c)
            } else {
                sb.append('%').append("%02X".format(b.toInt() and 0xFF))
            }
        }
        return sb.toString()
    }
}
