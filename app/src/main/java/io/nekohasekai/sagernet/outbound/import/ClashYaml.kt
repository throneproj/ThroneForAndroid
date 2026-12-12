package io.nekohasekai.sagernet.outbound.import

import io.nekohasekai.sagernet.outbound.json.JsonArray
import io.nekohasekai.sagernet.outbound.json.JsonNull
import io.nekohasekai.sagernet.outbound.json.JsonObject
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.composer.Composer
import org.yaml.snakeyaml.constructor.AbstractConstruct
import org.yaml.snakeyaml.constructor.Construct
import org.yaml.snakeyaml.constructor.ConstructorException
import org.yaml.snakeyaml.constructor.DuplicateKeyException
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.Mark
import org.yaml.snakeyaml.events.Event
import org.yaml.snakeyaml.events.ImplicitTuple
import org.yaml.snakeyaml.events.MappingStartEvent
import org.yaml.snakeyaml.events.NodeEvent
import org.yaml.snakeyaml.events.ScalarEvent
import org.yaml.snakeyaml.events.SequenceStartEvent
import org.yaml.snakeyaml.inspector.TagInspector
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.NodeId
import org.yaml.snakeyaml.nodes.NodeTuple
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.parser.Parser
import org.yaml.snakeyaml.parser.ParserImpl
import org.yaml.snakeyaml.reader.StreamReader
import org.yaml.snakeyaml.resolver.Resolver
import java.math.BigDecimal
import java.math.BigInteger
import java.util.Locale

/** The Clash YAML document reduced to its `proxies` sequence, each entry as a [JsonObject] tree. */
object ClashYaml {

    /**
     * Parser::clash (SubscriptionParser.cpp:415-442): null when the document is not a mapping with a `proxies`
     * sequence; the entries are returned untyped, [ClashProxy] applies the desktop's field conversions. YAML
     * errors propagate as exceptions (the caller reports them like the desktop's "YAML Exception" warning).
     */
    @JvmStatic
    fun proxies(text: String): List<JsonObject>? = document(text).proxies

    /** The parsed document: [proxies] null without a `proxies` sequence; [proxyProviders] null without a `proxy-providers` key. */
    class Document(@JvmField val proxies: List<JsonObject>?, @JvmField val mapping: Boolean, @JvmField val proxyProviders: List<ProxyProvider>?)

    /** clash::proxyProvider: an entry of the top-level proxy-providers mapping, named by its key. */
    class ProxyProvider(@JvmField val name: String, @JvmField val type: String, @JvmField val url: String)

    /** ReadProxyProviders (clash.cpp): in key order; anything but a mapping lists none. Provider fields fold case only. */
    private fun readProxyProviders(value: Any?): List<ProxyProvider> {
        val providers = convert(value) as? JsonObject ?: return emptyList()
        return providers.keys().sorted().map { name ->
            val provider = ClashProxy(providers[name] as? JsonObject ?: JsonObject(), ClashProxy.KeyMatch.Case)
            ProxyProvider(name, provider.string("type"), provider.string("url"))
        }
    }

    /**
     * [proxies] with what Parser::clash reports about a document without proxies. YAML errors propagate as exceptions.
     * Like the desktop's fkYAML, only the first document of a stream is read, plain scalars take fkYAML's types and a
     * repeated mapping key fails. A plain mapping is read one top-level value, and one sequence item, at a time; a
     * document with anchors, explicit tags, a top-level merge key or another root is composed whole, and its root's
     * values constructed one at a time. Both give the same result.
     */
    @JvmStatic
    fun document(text: String): Document {
        val clean = separatorTabs(sanitize(text))
        return try {
            StreamingRead(clean).read()
        } catch (e: Unsupported) {
            loadWhole(clean)
        }
    }

    // sanitizeClashYaml (SubscriptionParser.cpp:242-247): NULs and a leading BOM confuse the YAML reader.
    private fun sanitize(text: String): String {
        var s = text.replace("\u0000", "")
        if (s.startsWith("﻿")) s = s.substring(1)
        return s
    }

    private fun separatorTabs(text: String): String = if (text.indexOf('\t') < 0) text else ColonTabs(text).run()

    /**
     * SnakeYAML 2 refuses documents past 3 MB and unknown `!!` tags by default; fkYAML reads both, the text is already in
     * memory and no tag ever instantiates a class here. The alias and nesting limits stay at their defaults.
     */
    private fun loaderOptions() = LoaderOptions().apply {
        codePointLimit = Int.MAX_VALUE
        tagInspector = TagInspector { true }
    }

    /** Yaml(SafeConstructor(options)).load of the first document: the same Composer, so aliases and their limit are unchanged. */
    private fun loadWhole(text: String): Document {
        val options = loaderOptions()
        val composer = Composer(NonSpecificTag(ParserImpl(StreamReader(text), options)), FkResolver(), options)
        val root = if (composer.checkNode()) composer.node else null
        val constructor = NodeConstructor()
        if (root is MappingNode && root.tag == Tag.MAP && !root.isTwoStepsConstruction) return constructor.readRoot(root)
        return rootDocument(root?.let(constructor::constructNode))
    }

    private fun rootDocument(data: Any?): Document {
        val root = data as? Map<*, *> ?: return Document(null, false, null)
        val providers = if (root.containsKey("proxy-providers")) readProxyProviders(root["proxy-providers"]) else null
        return Document((root["proxies"] as? List<*>)?.let(::convertEntries), true, providers)
    }

    /** Each entry is released once converted, so the maps and their JsonObjects are never all alive together. */
    private fun convertEntries(entries: List<*>): List<JsonObject> {
        val out = ArrayList<JsonObject>(entries.size)
        @Suppress("UNCHECKED_CAST")
        val slots = entries as? ArrayList<Any?>
        for (i in entries.indices) {
            out.add(toEntry(entries[i]))
            slots?.set(i, null)
        }
        return out
    }

    private fun toEntry(value: Any?): JsonObject = (convert(value) as? JsonObject) ?: JsonObject()

    private fun convert(value: Any?): Any = when (value) {
        null -> JsonNull
        // fkYAML keeps a float a float: 1.0 is no bool and 1e15 reads as "1e+15". A float key reads as clashScalarText does.
        is Map<*, *> -> JsonObject().also { obj ->
            for ((k, v) in value) obj.setExact(if (k is Double) ClashProxy.formatDouble(k) else k.toString(), convert(v))
        }
        is List<*> -> JsonArray().also { arr -> for (v in value) arr.addExact(convert(v)) }
        is String, is Boolean, is Long, is Int, is Short, is Byte, is Double, is Float, is BigInteger, is BigDecimal -> value
        else -> value.toString()
    }

    /** The document needs what only the whole load does exactly. */
    private class Unsupported : RuntimeException()

    /** SafeConstructor's failure for a repeated key of the streamed root mapping. */
    private class RootDuplicateKey(root: Mark?, key: Any?, at: Mark?) : DuplicateKeyException(root, key, at)

    private class ScalarFailure(node: Node, problem: String) : ConstructorException(null, null, problem, node.startMark)

    /** fkYAML reads a scalar under the non-specific tag "!" as a string; SnakeYAML would resolve it like an untagged one. */
    private class NonSpecificTag(private val parser: Parser) : Parser by parser {
        override fun peekEvent(): Event? = asString(parser.peekEvent())

        override fun getEvent(): Event? = asString(parser.getEvent())

        private fun asString(event: Event?): Event? = if (event !is ScalarEvent || event.tag != "!") event else
            ScalarEvent(event.anchor, Tag.STR.value, ImplicitTuple(false, false), event.value, event.startMark, event.endMark, event.scalarStyle)
    }

    /** A plain scalar resolves to fkYAML's implicit type, so every other plain scalar stays the text the desktop reads. */
    private class FkResolver : Resolver() {
        override fun resolve(kind: NodeId, value: String?, implicit: Boolean): Tag =
            if (kind == NodeId.scalar && implicit) FkScalars.tag(value.orEmpty()) else super.resolve(kind, value, implicit)
    }

    /** create_scalar_node: a tagged scalar the conversion refuses fails the document; a resolved one is known to convert. */
    private class FkScalar(private val tag: Tag, private val problem: String) : AbstractConstruct() {
        override fun construct(node: Node): Any? {
            val value = (node as ScalarNode).value
            when (tag) {
                Tag.NULL -> if (value.isEmpty() || value in FkScalars.NULLS) return null
                Tag.BOOL -> FkScalars.bool(value)?.let { return it }
                Tag.INT -> FkScalars.integer(value, node.tag === FkScalars.IMPLICIT_INT)?.let { return it }
                else -> FkScalars.float(value)?.let { return it }
            }
            throw ScalarFailure(node, problem)
        }
    }

    /** SafeConstructor over one node at a time, each as a document of its own, with fkYAML's scalar conversions. */
    private class NodeConstructor : SafeConstructor(loaderOptions()) {
        init {
            // fkYAML refuses a repeated mapping key ("Detected duplication in mapping keys").
            isAllowDuplicateKeys = false
            yamlConstructors[Tag.NULL] = FkScalar(Tag.NULL, "Failed to convert a scalar to a null.")
            yamlConstructors[Tag.BOOL] = FkScalar(Tag.BOOL, "Failed to convert a scalar to a boolean.")
            yamlConstructors[Tag.INT] = FkScalar(Tag.INT, "Failed to convert a scalar to an integer.")
            yamlConstructors[Tag.FLOAT] = FkScalar(Tag.FLOAT, "Failed to convert a scalar to a floating point value")
            // "<<" merges only as a key; as a value it is text.
            yamlConstructors[Tag.MERGE] = yamlConstructors[Tag.STR]
            val untagged = OtherTag()
            for (tag in listOf(null, Tag.BINARY, Tag.TIMESTAMP, Tag.OMAP, Tag.PAIRS, Tag.SET)) yamlConstructors[tag] = untagged
        }

        /** fkYAML reads a node under any other tag (!foo, !!binary, !!set ...) as if it had none; an empty scalar is "". */
        private inner class OtherTag : AbstractConstruct() {
            override fun construct(node: Node): Any? = when {
                node !is ScalarNode -> collection(node).construct(node)
                node.isPlain && node.value.isNotEmpty() -> FkScalars.untagged(node.value)
                else -> node.value
            }

            override fun construct2ndStep(node: Node, data: Any?) = collection(node).construct2ndStep(node, data)

            private fun collection(node: Node): Construct = yamlConstructors.getValue(if (node is SequenceNode) Tag.SEQ else Tag.MAP)
        }

        fun constructNode(node: Node): Any? = constructDocument(node)

        /**
         * constructMapping2ndStep for a plain root, each value constructed as a document of its own and dropped unless
         * it is `proxies`. A node shared through an alias is constructed again instead of reused: flattenMapping left
         * it without merge keys or duplicates, so it constructs to an equal value. Recursive keys take the whole path.
         */
        fun readRoot(root: MappingNode): Document {
            flattenMapping(root)
            if (root.value.any { it.keyNode.isTwoStepsConstruction }) return rootDocument(constructNode(root))
            var proxies: Any? = null
            var proxyProviders: List<ProxyProvider>? = null
            for (tuple in root.value) {
                val key = constructNode(tuple.keyNode)
                val value = constructNode(tuple.valueNode)
                if (key == "proxies") proxies = value else if (key == "proxy-providers") proxyProviders = readProxyProviders(value)
            }
            return Document((proxies as? List<*>)?.let(::convertEntries), true, proxyProviders)
        }
    }

    /**
     * fkYAML 0.5.0's implicit scalar types (scalar_scanner::scan) and conversions (atoi, atof): null, bool, int and float
     * in its exact spellings; an int past int64 is read as uint64; a number its conversion refuses stays a string.
     */
    private object FkScalars {
        private const val STR = 0
        private const val NUL = 1
        private const val BOOL = 2
        private const val INT = 3
        private const val FLOAT = 4

        /** Node.isResolved is gone in SnakeYAML 2: only [FkResolver] hands out this instance, so identity marks an untagged int. */
        val IMPLICIT_INT = Tag(Tag.INT.value)

        val NULLS = setOf("~", "null", "Null", "NULL")
        private val TRUE = setOf("true", "True", "TRUE")
        private val FALSE = setOf("false", "False", "FALSE")
        private val INF = setOf("inf", "Inf", "INF")
        private val NAN = setOf("nan", "NaN", "NAN")
        private val DECIMAL = Regex("-?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
        private val NAN_PAYLOAD = Regex("nan\\([0-9a-z_]*\\)")
        private const val INT64_MAX = "9223372036854775807"
        private const val INT64_MIN = "9223372036854775808"
        private const val UINT64_MAX = "18446744073709551615"

        fun tag(value: String): Tag = when {
            value.isEmpty() -> Tag.NULL
            value == "<<" -> Tag.MERGE
            else -> when (scan(value)) {
                NUL -> Tag.NULL
                BOOL -> Tag.BOOL
                INT -> if (integer(value, true) != null) IMPLICIT_INT else Tag.STR
                FLOAT -> if (float(value) != null) Tag.FLOAT else Tag.STR
                else -> Tag.STR
            }
        }

        fun bool(value: String): Boolean? = if (value in TRUE) true else if (value in FALSE) false else null

        /** A plain scalar's value as fkYAML reads it without a tag. */
        fun untagged(value: String): Any? = when (tag(value)) {
            Tag.NULL -> null
            Tag.BOOL -> bool(value)
            Tag.INT -> integer(value, true)
            Tag.FLOAT -> float(value)
            else -> value
        }

        /** A Long, the decimal text of an untagged integer past Long.MAX_VALUE, or null. */
        fun integer(value: String, untagged: Boolean): Any? {
            if (value.isEmpty()) return null
            signed(value)?.let { return it }
            if (!untagged) return null
            val bits = unsigned(value) ?: return null
            return if (bits >= 0) bits else java.lang.Long.toUnsignedString(bits)
        }

        fun float(value: String): Double? {
            if (value.isEmpty()) return null
            var text = value
            if (value[0] == '-' || value[0] == '+') {
                if (value.length == 5 && value[1] == '.' && value.substring(2) in INF) {
                    return if (value[0] == '-') Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
                }
                if (value[0] == '+') text = value.substring(1)
            } else if (value.length == 4 && value[0] == '.') {
                if (value.substring(1) in INF) return Double.POSITIVE_INFINITY
                if (value.substring(1) in NAN) return Double.NaN
            }
            return fromChars(text)
        }

        // std::from_chars(general) taking the whole text; a result out of range, past the largest double or rounded to zero, fails.
        private fun fromChars(text: String): Double? {
            val negative = text.startsWith('-')
            val body = text.substring(if (negative) 1 else 0).lowercase(Locale.ROOT)
            if (body == "inf" || body == "infinity") return if (negative) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
            if (body == "nan" || NAN_PAYLOAD.matches(body)) return Double.NaN
            if (!DECIMAL.matches(text)) return null
            val number = text.toDouble()
            if (number.isInfinite()) return null
            if (number == 0.0 && text.takeWhile { it != 'e' && it != 'E' }.any { it in '1'..'9' }) return null
            return number
        }

        private fun scan(s: String): Int {
            when (s.length) {
                1 -> if (s[0] == '~') return NUL
                4 -> when (s[0]) {
                    'n', 'N' -> return if (s in NULLS) NUL else STR
                    't', 'T' -> return if (s in TRUE) BOOL else STR
                    '.' -> if (s.substring(1) in INF || s.substring(1) in NAN) return FLOAT
                }

                5 -> when (s[0]) {
                    'f', 'F' -> return if (s in FALSE) BOOL else STR
                    '+', '-' -> if (s[1] == '.' && s.substring(2) in INF) return FLOAT
                }
            }
            return number(s)
        }

        private fun number(s: String): Int {
            val n = s.length
            return when (s[0]) {
                '-' -> when {
                    n == 1 -> STR
                    digit(s[1]) -> if (n > 2) decimal(s, 2) else INT
                    s[1] == '.' -> if (n > 2) fraction(s, 2) else STR
                    else -> STR
                }

                '+' -> if (n > 1) decimal(s, 1) else STR
                '.' -> if (n > 1) fraction(s, 1) else STR
                '0' -> if (n > 1) afterZero(s, 1) else INT
                in '1'..'9' -> if (n > 1) decimal(s, 1) else INT
                else -> STR
            }
        }

        private fun decimal(s: String, from: Int): Int {
            var i = from
            while (digit(s[i])) if (++i == s.length) return INT
            return when (s[i]) {
                '.' -> if (i + 1 < s.length) fraction(s, i + 1) else FLOAT
                'e', 'E' -> if (i + 1 < s.length) exponent(s, i + 1) else STR
                else -> STR
            }
        }

        private fun fraction(s: String, from: Int): Int {
            for (i in from until s.length) {
                val c = s[i]
                if (digit(c)) continue
                if (c == 'e' || c == 'E') return if (i == s.length - 1) STR else exponent(s, i + 1)
                return STR
            }
            return FLOAT
        }

        private fun exponent(s: String, from: Int): Int {
            var i = from
            if (s[i] == '+' || s[i] == '-') {
                if (i == s.length - 1) return STR
                i++
            }
            while (i < s.length) if (!digit(s[i++])) return STR
            return FLOAT
        }

        private fun afterZero(s: String, from: Int): Int {
            val more = from + 1 < s.length
            return when (s[from]) {
                in '0'..'9' -> STR
                '.' -> if (more) fraction(s, from + 1) else FLOAT
                'e', 'E' -> if (more) exponent(s, from + 1) else STR
                'o' -> if (more && (from + 1 until s.length).all { s[it] in '0'..'7' }) INT else STR
                'x' -> if (more && (from + 1 until s.length).all { hex(s[it]) >= 0 }) INT else STR
                else -> STR
            }
        }

        // detail::atoi into int64_t: the digits wrap like the desktop's two's complement arithmetic.
        private fun signed(s: String): Long? = when {
            s[0] == '+' -> digits(s, 1, INT64_MAX)
            s[0] == '-' -> digits(s, 1, INT64_MIN)?.let { -it }
            s[0] != '0' -> digits(s, 0, INT64_MAX)
            s.length == 1 -> 0L
            s[1] == 'o' -> radix(s, 8)
            s[1] == 'x' -> radix(s, 16)
            else -> null
        }

        // detail::atoi into uint64_t, the bits as a Long; octal and hex have the same limits as for int64_t.
        private fun unsigned(s: String): Long? = when {
            s[0] == '+' -> digits(s, 1, UINT64_MAX)
            s[0] == '-' || s[0] == '0' -> null
            else -> digits(s, 0, UINT64_MAX)
        }

        private fun digits(s: String, from: Int, limit: String): Long? {
            val length = s.length - from
            if (length == 0 || length > limit.length) return null
            if (length == limit.length) {
                for (i in limit.indices) {
                    if (s[from + i] < limit[i]) break
                    if (s[from + i] > limit[i]) return null
                }
            }
            var number = 0L
            for (i in from until s.length) {
                if (!digit(s[i])) return null
                number = number * 10 + (s[i] - '0')
            }
            return number
        }

        private fun radix(s: String, radix: Int): Long? {
            val length = s.length - 2
            if (length == 0) return null
            if (radix == 8 && length > 22 || radix == 8 && length == 22 && s[2] > '1' || radix == 16 && length > 16) return null
            var number = 0L
            for (i in 2 until s.length) {
                val d = if (radix == 8) (if (s[i] in '0'..'7') s[i] - '0' else -1) else hex(s[i])
                if (d < 0) return null
                number = number * radix + d
            }
            return number
        }

        private fun digit(c: Char) = c in '0'..'9'

        private fun hex(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }
    }

    /**
     * fkYAML and yaml.v3 take a tab after the ':' of a key as a separator, SnakeYAML refuses it, so such a tab becomes
     * a space. Quoted and block scalars, comments and indentation keep their tabs (a tab in indentation fails on every side).
     */
    private class ColonTabs(private val text: String) {
        private val out = text.toCharArray()
        private var quote = NO_QUOTE
        private var flow = 0
        private var blockOwner = -1
        private var blockIndent = -1

        fun run(): String {
            var start = 0
            while (start < text.length) {
                val newline = text.indexOf('\n', start).let { if (it < 0) text.length else it }
                line(start, if (newline > start && text[newline - 1] == '\r') newline - 1 else newline)
                start = newline + 1
            }
            return String(out)
        }

        private fun line(start: Int, end: Int) {
            var i = start
            while (i < end && text[i] == ' ') i++
            if (blockOwner >= 0) {
                if (blank(i, end)) return
                val indent = i - start
                if (blockIndent < 0 && indent > blockOwner) blockIndent = indent
                if (blockIndent >= 0 && indent >= blockIndent) return
                blockOwner = -1
                blockIndent = -1
            }
            var tokenStart = true
            if (quote != NO_QUOTE) {
                i = closeQuote(start, end)
                if (i < 0) return
                tokenStart = false
            }
            // The column of the node a block scalar header belongs to: its key, or the "- " of its entry.
            var node = i - start
            while (i < end) {
                val c = text[i]
                when {
                    c == ' ' || c == '\t' -> i++
                    c == '#' && (i == start || text[i - 1] == ' ' || text[i - 1] == '\t') -> return
                    c == ':' && separator(i + 1, end) -> {
                        i++
                        while (i < end && (text[i] == ' ' || text[i] == '\t')) out[i++] = ' '
                        tokenStart = true
                    }

                    c == '[' || c == '{' -> {
                        flow++
                        i++
                        tokenStart = true
                    }

                    c == ']' || c == '}' -> {
                        if (flow > 0) flow--
                        i++
                        tokenStart = false
                    }

                    c == ',' && flow > 0 -> {
                        i++
                        tokenStart = true
                    }

                    tokenStart && (c == '|' || c == '>') && flow == 0 -> {
                        blockOwner = node
                        return
                    }

                    tokenStart && (c == '&' || c == '!') -> {
                        while (i < end && text[i] != ' ' && text[i] != '\t') i++
                    }

                    tokenStart && (c == '-' || c == '?') && separator(i + 1, end) -> {
                        node = i - start
                        i++
                    }

                    tokenStart && (c == '\'' || c == '"') -> {
                        node = i - start
                        quote = c
                        i = closeQuote(i + 1, end)
                        if (i < 0) return
                        tokenStart = false
                    }

                    else -> {
                        if (tokenStart) node = i - start
                        i = plainEnd(i, end)
                        tokenStart = false
                    }
                }
            }
        }

        private fun separator(i: Int, end: Int): Boolean {
            if (i >= end) return true
            val c = text[i]
            return c == ' ' || c == '\t' || flow > 0 && (c == ',' || c == '[' || c == ']' || c == '{' || c == '}')
        }

        private fun plainEnd(from: Int, end: Int): Int {
            var i = from + 1
            while (i < end) {
                val c = text[i]
                if (c == ':' && separator(i + 1, end)) break
                if ((c == ' ' || c == '\t') && i + 1 < end && text[i + 1] == '#') break
                if (flow > 0 && (c == ',' || c == '[' || c == ']' || c == '{' || c == '}')) break
                i++
            }
            return i
        }

        private fun blank(from: Int, end: Int): Boolean {
            for (i in from until end) if (text[i] != ' ' && text[i] != '\t') return false
            return true
        }

        /** The index after the closing quote, or -1 when the quoted scalar goes on past this line. */
        private fun closeQuote(from: Int, end: Int): Int {
            var i = from
            while (i < end) {
                val c = text[i]
                if (c == '\\' && quote == '"') {
                    i += 2
                } else if (c == quote && quote == '\'' && i + 1 < end && text[i + 1] == '\'') {
                    i += 2
                } else if (c == quote) {
                    quote = NO_QUOTE
                    return i + 1
                } else {
                    i++
                }
            }
            return -1
        }

        private companion object {
            const val NO_QUOTE = '\u0000'
        }
    }

    /** A top-level value: the first failure constructing it, for `proxies` its converted items, for `proxy-providers` the value. */
    private class Value(@JvmField val failure: RuntimeException?, @JvmField val items: List<JsonObject>?, @JvmField val value: Any? = null) {
        companion object {
            val NONE = Value(null, null)
        }
    }

    /**
     * The root mapping read field by field. Without anchors no node is shared, so each node constructs on its own as it
     * would inside the whole document. Failures are thrown in SafeConstructor's order once the document is read: a key
     * or a repeated key first, then the values of the fields.
     */
    private class StreamingRead(text: String) {
        private val options = loaderOptions()
        private val parser = ParserImpl(StreamReader(text), options)
        private val resolver = FkResolver()
        private val constructor = NodeConstructor()

        // Composer's nesting depth, counted the same way; past its limit the whole load fails with Composer's error.
        private var depth = 1

        fun read(): Document {
            parser.getEvent()
            if (parser.checkEvent(Event.ID.StreamEnd)) throw Unsupported()
            parser.getEvent()
            val root = parser.getEvent()
            if (root !is MappingStartEvent || root.tag != null || root.anchor != null) throw Unsupported()
            val fields = ArrayList<Value>()
            val lastField = HashMap<Any?, Int>()
            var keyFailure: RuntimeException? = null
            while (!parser.checkEvent(Event.ID.MappingEnd)) {
                val keyNode = compose()
                // A merged mapping can bring in `proxies` itself.
                if (keyNode.tag == Tag.MERGE) throw Unsupported()
                var key: Any? = null
                if (keyFailure == null) {
                    try {
                        key = constructor.constructNode(keyNode)
                        if (lastField.containsKey(key)) keyFailure = RootDuplicateKey(root.startMark, key, keyNode.startMark)
                    } catch (e: RuntimeException) {
                        keyFailure = e
                    }
                }
                val construct = keyFailure == null
                val value = readValue(construct, keep = construct && key == "proxies", keepValue = construct && key == "proxy-providers")
                if (construct) lastField[key] = fields.size
                fields.add(value)
            }
            // The mapping and document ends; later documents are not read.
            parser.getEvent()
            parser.getEvent()
            keyFailure?.let { throw it }
            for (field in fields) field.failure?.let { throw it }
            val proxies = lastField["proxies"]?.let { fields[it].items }
            val providers = lastField["proxy-providers"]?.let { readProxyProviders(fields[it].value) }
            return Document(proxies, true, providers)
        }

        /** A sequence is composed and constructed item by item; [keep] converts the items into entries, [keepValue] keeps any other value. */
        private fun readValue(construct: Boolean, keep: Boolean, keepValue: Boolean): Value {
            val start = parser.peekEvent()
            if (start !is SequenceStartEvent || start.tag != null || start.anchor != null) {
                val node = compose()
                if (!construct) return Value.NONE
                return try {
                    val value = constructor.constructNode(node)
                    if (keepValue) Value(null, null, value) else Value.NONE
                } catch (e: RuntimeException) {
                    Value(e, null)
                }
            }
            parser.getEvent()
            enter()
            val items = if (keep) ArrayList<JsonObject>() else null
            var failure: RuntimeException? = null
            while (!parser.checkEvent(Event.ID.SequenceEnd)) {
                val node = compose()
                if (!construct || failure != null) continue
                val item = try {
                    constructor.constructNode(node)
                } catch (e: RuntimeException) {
                    failure = e
                    continue
                }
                items?.add(toEntry(item))
            }
            depth--
            parser.getEvent()
            return Value(failure, items)
        }

        private fun enter() {
            if (depth > options.nestingDepthLimit) throw Unsupported()
            depth++
        }

        /** Composer.composeNode for a document without anchors or explicit tags. */
        private fun compose(): Node {
            val event = parser.getEvent()
            // Without anchors there are no aliases: the whole path takes over before anything is shared.
            if (event is NodeEvent && event.anchor != null) throw Unsupported()
            enter()
            val node = composeNode(event)
            depth--
            return node
        }

        private fun composeNode(event: Event): Node = when (event) {
            is ScalarEvent -> {
                if (event.tag != null) throw Unsupported()
                val tag = resolver.resolve(NodeId.scalar, event.value, event.implicit.canOmitTagInPlainScalar())
                ScalarNode(tag, true, event.value, event.startMark, event.endMark, event.scalarStyle)
            }

            is SequenceStartEvent -> {
                if (event.tag != null) throw Unsupported()
                val children = ArrayList<Node>()
                val tag = resolver.resolve(NodeId.sequence, null, event.implicit)
                val node = SequenceNode(tag, true, children, event.startMark, null, event.flowStyle)
                while (!parser.checkEvent(Event.ID.SequenceEnd)) children.add(compose())
                node.setEndMark(parser.getEvent().endMark)
                node
            }

            is MappingStartEvent -> {
                if (event.tag != null) throw Unsupported()
                val children = ArrayList<NodeTuple>()
                val tag = resolver.resolve(NodeId.mapping, null, event.implicit)
                val node = MappingNode(tag, true, children, event.startMark, null, event.flowStyle)
                while (!parser.checkEvent(Event.ID.MappingEnd)) {
                    val key = compose()
                    if (key.tag == Tag.MERGE) node.setMerged(true)
                    children.add(NodeTuple(key, compose()))
                }
                node.setEndMark(parser.getEvent().endMark)
                node
            }

            else -> throw Unsupported()
        }
    }
}
