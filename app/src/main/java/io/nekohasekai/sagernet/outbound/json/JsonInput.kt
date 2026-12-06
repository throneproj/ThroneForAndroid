package io.nekohasekai.sagernet.outbound.json

import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.CharBuffer

/**
 * INPUT side only: QJsonDocument::fromJson (Qt 6.12 qjsonparser.cpp) ported over the UTF-8 bytes of the text, so it
 * accepts and refuses exactly what the desktop does, then gives [JsonObject]/[JsonArray] with sorted keys.
 * org.json output (`toString()`) must never be used for contract strings because it escapes `/`.
 */
object JsonInput {

    // QJsonParseError::ParseError
    const val UNTERMINATED_OBJECT = 1
    const val MISSING_NAME_SEPARATOR = 2
    const val UNTERMINATED_ARRAY = 3
    const val MISSING_VALUE_SEPARATOR = 4
    const val ILLEGAL_VALUE = 5
    const val ILLEGAL_NUMBER = 7
    const val ILLEGAL_ESCAPE_SEQUENCE = 8
    const val ILLEGAL_UTF8_STRING = 9
    const val UNTERMINATED_STRING = 10
    const val MISSING_OBJECT = 11
    const val DEEP_NESTING = 12
    const val GARBAGE_AT_END = 14

    private const val NESTING_LIMIT = 1024
    private const val TWO_POW_63 = 9.223372036854775808E18

    /** [value] is the top-level object or array; else null, with the QJsonParseError [error] at UTF-8 byte [offset]. */
    class Result(val value: Any?, val error: Int, val offset: Int)

    @JvmStatic
    fun parse(text: String): Result = Parser(text.toByteArray(Charsets.UTF_8)).document()

    /** QJsonDocument::fromJson(QByteArray): unlike a String, raw bytes can hold malformed UTF-8, refused as Qt does. */
    @JvmStatic
    fun parse(bytes: ByteArray): Result = Parser(bytes).document()

    @JvmStatic
    fun parseObjectOrNull(bytes: ByteArray): JsonObject? = parse(bytes).value as? JsonObject

    @JvmStatic
    fun parseObject(bytes: ByteArray): JsonObject = parseObjectOrNull(bytes) ?: JsonObject()

    /** QString2QJsonObject (Utils.cpp): an empty object on any failure or when the text is not an object. */
    @JvmStatic
    fun parseObject(text: String): JsonObject = parseObjectOrNull(text) ?: JsonObject()

    @JvmStatic
    fun parseObjectOrNull(text: String): JsonObject? = parse(text).value as? JsonObject

    /** The top-level object or array of [text]; null when it does not parse (a QJsonDocument holds nothing else). */
    @JvmStatic
    fun parseValue(text: String): Any? = parse(text).value

    /** QJsonParseError::errorString(). English on both apps: the desktop ships no qtbase translations. */
    @JvmStatic
    fun errorString(error: Int): String = when (error) {
        0 -> "no error occurred"
        UNTERMINATED_OBJECT -> "unterminated object"
        MISSING_NAME_SEPARATOR -> "missing name separator"
        UNTERMINATED_ARRAY -> "unterminated array"
        MISSING_VALUE_SEPARATOR -> "missing value separator"
        ILLEGAL_VALUE -> "illegal value"
        6 -> "invalid termination by number"
        ILLEGAL_NUMBER -> "illegal number"
        ILLEGAL_ESCAPE_SEQUENCE -> "invalid escape sequence"
        ILLEGAL_UTF8_STRING -> "invalid UTF8 string"
        UNTERMINATED_STRING -> "unterminated string"
        MISSING_OBJECT -> "object is missing after a comma"
        DEEP_NESTING -> "too deeply nested document"
        13 -> "too large document"
        GARBAGE_AT_END -> "garbage at the end of the document"
        else -> ""
    }

    /**
     * The 1-based line and column of a [Result.offset] in [text], the offset clamped to the text. The column counts
     * UTF-8 bytes (SubscriptionParser.cpp), or UTF-16 units with [utf16] (Validation::JsonObject).
     */
    @JvmStatic
    @JvmOverloads
    fun lineColumn(text: String, offset: Int, utf16: Boolean = false): IntArray {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val end = offset.coerceIn(0, utf8.size)
        var line = 1
        var lineStart = 0
        for (i in 0 until end) {
            if (utf8[i] == '\n'.code.toByte()) {
                line++
                lineStart = i + 1
            }
        }
        val column = if (utf16) String(utf8, lineStart, end - lineStart, Charsets.UTF_8).length else end - lineStart
        return intArrayOf(line, column + 1)
    }

    private class Failure(val error: Int) : RuntimeException(null, null, false, false)

    private class Parser(private val json: ByteArray) {
        private val end = json.size
        private var pos = 0
        private var nesting = 0

        fun document(): Result {
            // eatBOM: one UTF-8 mark, only when more than the mark follows.
            if (end > 3 && json[0] == 0xEF.toByte() && json[1] == 0xBB.toByte() && json[2] == 0xBF.toByte()) pos = 3
            return try {
                if (!eatSpace()) throw Failure(ILLEGAL_VALUE)
                val value = value()
                if (eatSpace()) throw Failure(GARBAGE_AT_END)
                // A valid string, number, bool or null is IllegalValue at offset 0 (QJsonDocument::fromJson).
                if (value is JsonObject || value is JsonArray) Result(value, 0, 0) else Result(null, ILLEGAL_VALUE, 0)
            } catch (f: Failure) {
                Result(null, f.error, pos)
            }
        }

        private fun eatSpace(): Boolean {
            while (pos < end) {
                val b = json[pos].toInt()
                if (b != 0x20 && b != 0x09 && b != 0x0A && b != 0x0D) break
                pos++
            }
            return pos < end
        }

        // Consumes the byte after the whitespace even when it is not a structural token, as Qt does.
        private fun nextToken(): Int {
            if (!eatSpace()) return 0
            return when (val token = json[pos++].toInt()) {
                '['.code, '{'.code, ':'.code, ','.code, ']'.code, '}'.code, '"'.code -> token
                else -> 0
            }
        }

        private fun value(): Any = when (json[pos++].toInt()) {
            'n'.code -> literal("ull", JsonNull)
            't'.code -> literal("rue", true)
            'f'.code -> literal("alse", false)
            '"'.code -> string()
            '['.code -> array()
            '{'.code -> obj()
            ','.code -> throw Failure(ILLEGAL_VALUE)
            ']'.code, '}'.code -> throw Failure(MISSING_OBJECT)
            else -> {
                pos--
                number()
            }
        }

        // Compares byte by byte and stops after the first mismatch, which sets the error offset.
        private fun literal(rest: String, value: Any): Any {
            if (end - pos < rest.length) throw Failure(ILLEGAL_VALUE)
            for (c in rest) if (json[pos++].toInt() != c.code) throw Failure(ILLEGAL_VALUE)
            return value
        }

        private fun array(): JsonArray {
            if (++nesting > NESTING_LIMIT) throw Failure(DEEP_NESTING)
            val out = JsonArray()
            if (!eatSpace()) throw Failure(UNTERMINATED_ARRAY)
            if (json[pos] == ']'.code.toByte()) {
                pos++
            } else {
                while (true) {
                    if (!eatSpace()) throw Failure(UNTERMINATED_ARRAY)
                    out.add(value())
                    val token = nextToken()
                    if (token == ']'.code) break
                    if (token != ','.code) {
                        throw Failure(if (eatSpace()) MISSING_VALUE_SEPARATOR else UNTERMINATED_ARRAY)
                    }
                }
            }
            nesting--
            return out
        }

        private fun obj(): JsonObject {
            if (++nesting > NESTING_LIMIT) throw Failure(DEEP_NESTING)
            val members = HashMap<String, Any>()
            var token = nextToken()
            while (token == '"'.code) {
                val key = string()
                if (nextToken() != ':'.code) throw Failure(MISSING_NAME_SEPARATOR)
                if (!eatSpace()) throw Failure(UNTERMINATED_OBJECT)
                members[key] = value()
                token = nextToken()
                if (token != ','.code) break
                token = nextToken()
                if (token == '}'.code) throw Failure(MISSING_OBJECT)
            }
            if (token != '}'.code) throw Failure(UNTERMINATED_OBJECT)
            nesting--
            // A duplicate key keeps its last value; a QJsonObject is a sorted map.
            val out = JsonObject()
            for (key in members.keys.sorted()) out[key] = members[key]
            return out
        }

        // Entered after the opening quote.
        private fun string(): String {
            val start = pos
            while (pos < end && json[pos] != '"'.code.toByte() && json[pos] != '\\'.code.toByte()) pos++
            if (pos >= end || json[pos] == '"'.code.toByte()) {
                // Qt's first pass checks the UTF-8 before it notices the missing quote.
                val text = utf8(start, pos)
                if (++pos > end) throw Failure(UNTERMINATED_STRING)
                return text
            }
            pos = start
            val out = StringBuilder()
            while (pos < end) {
                val b = json[pos]
                if (b == '"'.code.toByte()) break
                if (b == '\\'.code.toByte()) {
                    escape(out)
                } else {
                    val run = pos
                    while (pos < end && json[pos] != '"'.code.toByte() && json[pos] != '\\'.code.toByte()) pos++
                    out.append(utf8(run, pos))
                }
            }
            if (++pos > end) throw Failure(UNTERMINATED_STRING)
            return out.toString()
        }

        // scanUtf8Char: a malformed sequence is IllegalUTF8String at its first byte, never a replacement character.
        private fun utf8(from: Int, to: Int): String {
            if ((from until to).none { json[it] < 0 }) return String(json, from, to - from, Charsets.ISO_8859_1)
            val input = ByteBuffer.wrap(json, from, to - from)
            val output = CharBuffer.allocate(to - from)
            if (Charsets.UTF_8.newDecoder().decode(input, output, true).isError) {
                pos = input.position()
                throw Failure(ILLEGAL_UTF8_STRING)
            }
            return String(output.array(), 0, output.position())
        }

        // scanEscapeSequence: an unknown escape stands for the byte after the backslash.
        private fun escape(out: StringBuilder) {
            if (++pos >= end) throw Failure(ILLEGAL_ESCAPE_SEQUENCE)
            when (val escaped = json[pos++].toInt() and 0xFF) {
                'b'.code -> out.append('\b')
                'f'.code -> out.append('\u000C')
                'n'.code -> out.append('\n')
                'r'.code -> out.append('\r')
                't'.code -> out.append('\t')
                'u'.code -> {
                    if (pos > end - 4) throw Failure(ILLEGAL_ESCAPE_SEQUENCE)
                    var ch = 0
                    repeat(4) {
                        val digit = hexDigit(json[pos].toInt())
                        if (digit < 0) throw Failure(ILLEGAL_ESCAPE_SEQUENCE)
                        ch = (ch shl 4) or digit
                        pos++
                    }
                    out.append(ch.toChar())
                }
                // Qt keeps only the lead byte of a multi-byte character, so its continuation byte is invalid UTF-8.
                else -> {
                    if (escaped >= 0x80) throw Failure(ILLEGAL_UTF8_STRING)
                    out.append(escaped.toChar())
                }
            }
        }

        private fun hexDigit(b: Int): Int = when (b) {
            in '0'.code..'9'.code -> b - '0'.code
            in 'a'.code..'f'.code -> b - 'a'.code + 10
            in 'A'.code..'F'.code -> b - 'A'.code + 10
            else -> -1
        }

        private fun isDigit(index: Int): Boolean =
            index < end && json[index] >= '0'.code.toByte() && json[index] <= '9'.code.toByte()

        // parseNumber: [-] (0 | digits) [. digits] [e|E [+|-] digits]; the error offset is the end of that scan.
        private fun number(): Any {
            val start = pos
            var isInt = true
            if (pos < end && json[pos] == '-'.code.toByte()) pos++
            if (pos < end && json[pos] == '0'.code.toByte()) {
                pos++
            } else {
                while (isDigit(pos)) pos++
            }
            if (pos < end && json[pos] == '.'.code.toByte()) {
                pos++
                while (isDigit(pos)) {
                    isInt = isInt && json[pos] == '0'.code.toByte()
                    pos++
                }
            }
            if (pos < end && (json[pos] == 'e'.code.toByte() || json[pos] == 'E'.code.toByte())) {
                isInt = false
                pos++
                if (pos < end && (json[pos] == '-'.code.toByte() || json[pos] == '+'.code.toByte())) pos++
                while (isDigit(pos)) pos++
            }
            val number = String(json, start, pos - start, Charsets.ISO_8859_1)
            if (isInt) number.toLongOrNull()?.let { return it }
            val d = asciiToDouble(number) ?: throw Failure(ILLEGAL_NUMBER)
            // convertDoubleTo: a whole number within the qint64 range is stored as an integer.
            return if (d >= -TWO_POW_63 && d < TWO_POW_63 && d == Math.rint(d)) d.toLong() else d
        }

        // qt_asciiToDouble: overflow fails, and so does a non-zero mantissa that underflows to 0.
        private fun asciiToDouble(number: String): Double? {
            val d = try {
                java.lang.Double.parseDouble(number)
            } catch (e: NumberFormatException) {
                return null
            }
            if (d.isInfinite() || d.isNaN()) return null
            if (d == 0.0) {
                for (c in number) {
                    if (c in '1'..'9') return null
                    if (c == 'e' || c == 'E') break
                }
            }
            return d
        }
    }

    /** Keys are inserted in sorted order because a QJsonObject is a sorted map and the desktop iterates it as such. */
    @JvmStatic
    fun fromOrgJson(obj: JSONObject): JsonObject {
        val out = JsonObject()
        val keys = ArrayList<String>()
        val it = obj.keys()
        while (it.hasNext()) keys.add(it.next())
        keys.sort()
        for (key in keys) out[key] = fromOrgJsonValue(obj.opt(key))
        return out
    }

    @JvmStatic
    fun fromOrgJson(arr: JSONArray): JsonArray {
        val out = JsonArray()
        for (i in 0 until arr.length()) out.add(fromOrgJsonValue(arr.opt(i)))
        return out
    }

    @JvmStatic
    fun fromOrgJsonValue(value: Any?): Any = when {
        value == null || value === JSONObject.NULL -> JsonNull
        value is JSONObject -> fromOrgJson(value)
        value is JSONArray -> fromOrgJson(value)
        else -> JsonValues.normalize(value)
    }
}
