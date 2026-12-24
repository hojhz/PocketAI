package com.pocketmoe.app.core.util

/**
 * 极简 JSON 解析 / 序列化（纯 Kotlin，无 Android、org.json 依赖，可直接在 JVM 单测中使用）。
 *
 * 解析结果：对象 → Map<String, Any?>（保持键顺序），数组 → List<Any?>，
 * 整数 → Long，带小数或指数的数字 → Double，字符串 / Boolean / null 原样。
 * 非法输入抛 IllegalArgumentException。
 */
object MiniJson {
    /** 最大嵌套深度，避免恶意输入导致栈溢出。 */
    private const val MAX_DEPTH = 64

    /** 解析 JSON 文本。非法输入抛 IllegalArgumentException。 */
    fun parse(text: String): Any? {
        val source = if (text.startsWith("\uFEFF")) text.substring(1) else text
        val parser = Parser(source)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) {
            throw IllegalArgumentException("JSON 末尾存在多余内容（位置 ${parser.index}）")
        }
        return value
    }

    /**
     * 序列化为 JSON 文本。支持 Map / List / String / Long / Int / Double / Float / Boolean / null；
     * 其他类型输出其 toString() 的 JSON 字符串。NaN / Infinity 输出 null。
     */
    fun stringify(value: Any?): String = buildString { appendValue(this, value) }

    private fun appendValue(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> appendQuoted(out, value)
            is Boolean -> out.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> out.append(value.toString())
            is Double -> out.append(if (value.isFinite()) value.toString() else "null")
            is Float -> out.append(if (value.isFinite()) value.toString() else "null")
            is Number -> out.append(value.toString())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((key, item) in value) {
                    if (!first) out.append(',')
                    first = false
                    appendQuoted(out, key?.toString() ?: "null")
                    out.append(':')
                    appendValue(out, item)
                }
                out.append('}')
            }
            is List<*> -> {
                out.append('[')
                var first = true
                for (item in value) {
                    if (!first) out.append(',')
                    first = false
                    appendValue(out, item)
                }
                out.append(']')
            }
            else -> appendQuoted(out, value.toString())
        }
    }

    private fun appendQuoted(out: StringBuilder, text: String) {
        out.append('"')
        for (c in text) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> {
                    if (c < ' ') {
                        out.append("\\u")
                        out.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        out.append(c)
                    }
                }
            }
        }
        out.append('"')
    }

    /**
     * 递归下降解析器。严格遵循 JSON 数字 / 字符串语法：
     * 拒绝前导零、尾随逗号、未转义控制字符、非法转义和多余内容。
     */
    private class Parser(private val src: String) {
        var index: Int = 0

        fun atEnd(): Boolean = index >= src.length

        fun skipWhitespace() {
            while (index < src.length) {
                when (src[index]) {
                    ' ', '\t', '\n', '\r' -> index++
                    else -> return
                }
            }
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (index >= src.length) throw IllegalArgumentException("JSON 意外结束")
            return when (val c = src[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> {
                    expectWord("true")
                    true
                }
                'f' -> {
                    expectWord("false")
                    false
                }
                'n' -> {
                    expectWord("null")
                    null
                }
                else -> if (c == '-' || c in '0'..'9') {
                    parseNumber()
                } else {
                    throw IllegalArgumentException("JSON 非法字符 '$c'（位置 $index）")
                }
            }
        }

        private fun expectWord(word: String) {
            if (!src.startsWith(word, index)) {
                throw IllegalArgumentException("JSON 字面量非法（位置 $index）")
            }
            index += word.length
        }

        private fun parseObject(): Map<String, Any?> {
            depthGuard()
            index++ // '{'
            val result = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (index < src.length && src[index] == '}') {
                index++
                depth--
                return result
            }
            while (true) {
                skipWhitespace()
                if (index >= src.length) throw IllegalArgumentException("JSON 对象未闭合")
                if (src[index] != '"') throw IllegalArgumentException("JSON 对象键必须是字符串（位置 $index）")
                val key = parseString()
                skipWhitespace()
                if (index >= src.length || src[index] != ':') {
                    throw IllegalArgumentException("JSON 对象缺少 ':'（位置 $index）")
                }
                index++
                val value = parseValue()
                result[key] = value
                skipWhitespace()
                if (index >= src.length) throw IllegalArgumentException("JSON 对象未闭合")
                when (src[index]) {
                    ',' -> index++
                    '}' -> {
                        index++
                        depth--
                        return result
                    }
                    else -> throw IllegalArgumentException("JSON 对象缺少 ',' 或 '}'（位置 $index）")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            depthGuard()
            index++ // '['
            val result = ArrayList<Any?>()
            skipWhitespace()
            if (index < src.length && src[index] == ']') {
                index++
                depth--
                return result
            }
            while (true) {
                result.add(parseValue())
                skipWhitespace()
                if (index >= src.length) throw IllegalArgumentException("JSON 数组未闭合")
                when (src[index]) {
                    ',' -> index++
                    ']' -> {
                        index++
                        depth--
                        return result
                    }
                    else -> throw IllegalArgumentException("JSON 数组缺少 ',' 或 ']'（位置 $index）")
                }
            }
        }

        private fun parseString(): String {
            index++ // 起始引号
            val sb = StringBuilder()
            while (true) {
                if (index >= src.length) throw IllegalArgumentException("JSON 字符串未闭合")
                val c = src[index++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (index >= src.length) throw IllegalArgumentException("JSON 转义不完整")
                        val escaped = src[index++]
                        when (escaped) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (index + 4 > src.length) {
                                    throw IllegalArgumentException("JSON unicode 转义不完整")
                                }
                                var code = 0
                                for (i in 0 until 4) {
                                    val digit = hexValue(src[index + i])
                                    if (digit < 0) {
                                        throw IllegalArgumentException("JSON unicode 转义非法（位置 ${index + i}）")
                                    }
                                    code = (code shl 4) or digit
                                }
                                index += 4
                                sb.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("JSON 非法转义 '\\$escaped'（位置 ${index - 1}）")
                        }
                    }
                    else -> {
                        if (c < ' ') {
                            throw IllegalArgumentException("JSON 字符串包含未转义的控制字符（位置 ${index - 1}）")
                        }
                        sb.append(c)
                    }
                }
            }
        }

        private fun parseNumber(): Any {
            val start = index
            if (src[index] == '-') index++
            if (index >= src.length) throw IllegalArgumentException("JSON 数字格式非法（位置 $start）")
            when (src[index]) {
                '0' -> index++
                in '1'..'9' -> while (index < src.length && src[index] in '0'..'9') index++
                else -> throw IllegalArgumentException("JSON 数字格式非法（位置 $start）")
            }
            var integral = true
            if (index < src.length && src[index] == '.') {
                integral = false
                index++
                if (index >= src.length || src[index] !in '0'..'9') {
                    throw IllegalArgumentException("JSON 数字格式非法（位置 $start）")
                }
                while (index < src.length && src[index] in '0'..'9') index++
            }
            if (index < src.length && (src[index] == 'e' || src[index] == 'E')) {
                integral = false
                index++
                if (index < src.length && (src[index] == '+' || src[index] == '-')) index++
                if (index >= src.length || src[index] !in '0'..'9') {
                    throw IllegalArgumentException("JSON 数字格式非法（位置 $start）")
                }
                while (index < src.length && src[index] in '0'..'9') index++
            }
            val token = src.substring(start, index)
            if (integral) {
                token.toLongOrNull()?.let { return it }
            }
            val double = token.toDoubleOrNull()
            if (double == null || !double.isFinite()) {
                throw IllegalArgumentException("JSON 数字超出范围：$token")
            }
            return double
        }

        private fun hexValue(c: Char): Int = when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> -1
        }

        private var depth = 0

        private fun depthGuard() {
            depth++
            if (depth > MAX_DEPTH) throw IllegalArgumentException("JSON 嵌套过深")
        }
    }
}
