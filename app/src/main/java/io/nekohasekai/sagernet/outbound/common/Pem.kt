package io.nekohasekai.sagernet.outbound.common

import io.nekohasekai.sagernet.outbound.QtStrings
import io.nekohasekai.sagernet.outbound.link.Base64Strict

/** Configs::Pem (Pem.cpp): certificates and private keys as PEM text, the only form the core reads. */
object Pem {

    enum class Kind { Certificate, PrivateKey, OpenVPNKey }

    /** A larger file counts as holding nothing. */
    const val MAX_FILE_SIZE = 1024L * 1024

    private const val BEGIN = "-----BEGIN "
    private const val DASHES = "-----"

    private const val INTEGER = 0x02
    private const val BIT_STRING = 0x03
    private const val OCTET_STRING = 0x04
    private const val SEQUENCE = 0x30
    private const val VERSION = 0xA0

    private val OPENSSH_MAGIC = "openssh-key-v1\u0000".toByteArray(Charsets.ISO_8859_1)

    private class DerElement(val tag: Int, val start: Int, val end: Int)

    /** The PEM text a chosen PEM or DER file holds: every certificate, or the first key; "" when there is none. */
    @JvmStatic
    fun fromFile(data: ByteArray, kind: Kind): String {
        if (data.isEmpty() || data.size > MAX_FILE_SIZE) return ""
        val text = String(data, Charsets.UTF_8)
        if (text.contains(BEGIN)) return wantedBlocks(text.removePrefix("\uFEFF"), kind)
        val type = when (kind) {
            Kind.Certificate -> if (isCertificate(data)) "CERTIFICATE" else ""
            Kind.PrivateKey -> privateKeyType(data)
            Kind.OpenVPNKey -> ""
        }
        return if (type.isEmpty()) "" else wrap(type, data)
    }

    /** The PEM type of a DER or OpenSSH private key, told from its structure; "" for anything else. */
    @JvmStatic
    fun privateKeyType(der: ByteArray): String {
        if (der.size >= OPENSSH_MAGIC.size && der.copyOfRange(0, OPENSSH_MAGIC.size).contentEquals(OPENSSH_MAGIC)) return "OPENSSH PRIVATE KEY"
        val elements = rootElements(der)
        val tags = elements.map { it.tag }
        return when {
            tags.take(3) == listOf(INTEGER, SEQUENCE, OCTET_STRING) -> "PRIVATE KEY"
            tags == listOf(SEQUENCE, OCTET_STRING) -> "ENCRYPTED PRIVATE KEY"
            tags.take(2) == listOf(INTEGER, OCTET_STRING) &&
                der.copyOfRange(elements[0].start, elements[0].end).contentEquals(byteArrayOf(1)) -> "EC PRIVATE KEY"
            tags == List(6) { INTEGER } -> "DSA PRIVATE KEY"
            tags.take(9) == List(9) { INTEGER } -> "RSA PRIVATE KEY"
            else -> ""
        }
    }

    @JvmStatic
    fun wrap(type: String, der: ByteArray): String =
        (listOf("$BEGIN$type$DASHES") + Base64Strict.encode(der).chunked(64) + "-----END $type$DASHES").joinToString("\n")

    // Only the wanted blocks, so a file with both never puts a private key into a certificate field.
    private fun wantedBlocks(text: String, kind: Kind): String {
        val kept = ArrayList<String>()
        val block = ArrayList<String>()
        var type = ""
        for (raw in text.split('\n')) {
            val line = QtStrings.trimmed(raw)
            if (line.startsWith(BEGIN) && line.endsWith(DASHES) && line.length > BEGIN.length + DASHES.length) {
                type = line.substring(BEGIN.length, line.length - DASHES.length)
                block.clear()
                block.add(line)
            } else if (block.isNotEmpty() && line.isNotEmpty()) {
                block.add(line)
                if (line != "-----END $type$DASHES") continue
                if (isWanted(type, kind)) {
                    kept.addAll(block)
                    if (kind != Kind.Certificate) break
                }
                block.clear()
            }
        }
        return kept.joinToString("\n")
    }

    private fun isWanted(type: String, kind: Kind): Boolean = when (kind) {
        Kind.Certificate -> type == "CERTIFICATE"
        Kind.PrivateKey -> type == "PRIVATE KEY" || type.endsWith(" PRIVATE KEY")
        Kind.OpenVPNKey -> type.startsWith("OpenVPN ")
    }

    // Signing requests and revocation lists have the same outer shape, so the inner one decides.
    private fun isCertificate(der: ByteArray): Boolean {
        val root = rootElements(der)
        if (root.map { it.tag } != listOf(SEQUENCE, SEQUENCE, BIT_STRING)) return false
        val body = elementsOf(der, root[0]).map { it.tag }
        return body.drop(if (body.firstOrNull() == VERSION) 1 else 0).take(6) == listOf(INTEGER) + List(5) { SEQUENCE }
    }

    /** The elements of the one SEQUENCE that is all of [der]. */
    private fun rootElements(der: ByteArray): List<DerElement> {
        val root = elementAt(der, 0, der.size)
        return if (root != null && root.tag == SEQUENCE && root.end == der.size) elementsOf(der, root) else emptyList()
    }

    /** None when one of them is malformed. */
    private fun elementsOf(der: ByteArray, parent: DerElement): List<DerElement> {
        val elements = ArrayList<DerElement>()
        var pos = parent.start
        while (pos < parent.end && elements.size <= 16) {
            val element = elementAt(der, pos, parent.end) ?: return emptyList()
            elements.add(element)
            pos = element.end
        }
        return elements
    }

    private fun elementAt(der: ByteArray, pos: Int, limit: Int): DerElement? {
        if (pos + 2 > limit) return null
        val tag = der[pos].toInt() and 0xFF
        var length = der[pos + 1].toLong() and 0xFF
        var start = pos + 2
        if (length and 0x80L != 0L) {
            val bytes = (length and 0x7F).toInt()
            if (bytes == 0 || bytes > 4 || start + bytes > limit) return null
            length = 0
            for (i in 0 until bytes) length = (length shl 8) or (der[start + i].toLong() and 0xFF)
            start += bytes
        }
        if (length > limit - start) return null
        return DerElement(tag, start, start + length.toInt())
    }
}
