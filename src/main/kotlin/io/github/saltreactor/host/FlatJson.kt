/*
 * Salt Reactor - 极简扁平 JSON 解析/转义。
 * SPDX-License-Identifier: MIT
 *
 * 插件与原生辅助进程之间只交换扁平对象（无嵌套、无数组），
 * 因此不需要引入额外的 JSON 依赖。
 */
package io.github.saltreactor.host

internal object FlatJson {

    fun parse(text: String): Map<String, Any?> {
        val parser = Parser(text)
        val result = LinkedHashMap<String, Any?>()
        parser.skipWhitespace()
        parser.expect('{')
        parser.skipWhitespace()
        if (parser.peek() == '}') {
            parser.skipOne()
            return result
        }
        while (true) {
            parser.skipWhitespace()
            val key = parser.readString()
            parser.skipWhitespace()
            parser.expect(':')
            parser.skipWhitespace()
            result[key] = parser.readValue()
            parser.skipWhitespace()
            when (parser.next()) {
                ',' -> continue
                '}' -> return result
                else -> throw IllegalArgumentException("JSON 语法错误：缺少逗号或右花括号")
            }
        }
    }

    fun escape(value: String): String {
        val builder = StringBuilder(value.length + 8)
        for (c in value) {
            when (c) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> if (c < ' ') {
                    builder.append("\\u").append(String.format("%04x", c.code))
                } else {
                    builder.append(c)
                }
            }
        }
        return builder.toString()
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun skipOne() {
            if (index < text.length) index++
        }

        fun peek(): Char = if (index < text.length) text[index] else '\u0000'

        fun next(): Char {
            if (index >= text.length) throw IllegalArgumentException("JSON 意外结束")
            return text[index++]
        }

        fun expect(c: Char) {
            if (next() != c) throw IllegalArgumentException("JSON 语法错误：期望 '$c'")
        }

        fun skipWhitespace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        fun readString(): String {
            expect('"')
            val builder = StringBuilder()
            while (true) {
                val c = next()
                when (c) {
                    '"' -> return builder.toString()
                    '\\' -> when (val escaped = next()) {
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '/' -> builder.append('/')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000C')
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'u' -> {
                            if (index + 4 > text.length) throw IllegalArgumentException("JSON \\u 转义不完整")
                            builder.append(text.substring(index, index + 4).toInt(16).toChar())
                            index += 4
                        }
                        else -> throw IllegalArgumentException("JSON 非法转义：\\$escaped")
                    }
                    else -> builder.append(c)
                }
            }
        }

        fun readValue(): Any? {
            if (index >= text.length) throw IllegalArgumentException("JSON 意外结束")
            return when (val c = text[index]) {
                '"' -> readString()
                't' -> { expectWord("true"); true }
                'f' -> { expectWord("false"); false }
                'n' -> { expectWord("null"); null }
                else -> if (c == '-' || c.isDigit()) readNumber()
                else throw IllegalArgumentException("JSON 非法值起始字符：$c")
            }
        }

        private fun expectWord(word: String) {
            if (!text.startsWith(word, index)) throw IllegalArgumentException("JSON 非法字面量")
            index += word.length
        }

        private fun readNumber(): Double {
            val start = index
            if (peek() == '-') index++
            while (index < text.length && (text[index].isDigit() || text[index] == '.' ||
                        text[index] == 'e' || text[index] == 'E' || text[index] == '+' ||
                        text[index] == '-')
            ) {
                index++
            }
            return text.substring(start, index).toDoubleOrNull()
                ?: throw IllegalArgumentException("JSON 非法数字")
        }
    }
}
