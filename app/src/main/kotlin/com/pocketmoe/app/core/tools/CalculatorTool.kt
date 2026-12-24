package com.pocketmoe.app.core.tools

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/** 工具执行的统一结果。 */
sealed interface ToolOutcome {
    data class Ok(val text: String) : ToolOutcome
    data class Fail(val message: String) : ToolOutcome
}

/** 计算器内部的语法 / 格式错误。 */
private class CalculatorException(message: String) : Exception(message)

/**
 * 安全四则运算计算器。
 *
 * 语法（不执行任何代码，不调用脚本引擎）：
 * - 加减乘除：+ - * /，乘除优先、左结合；
 * - 一元正负号：-5、-(1+2)、3*-2；
 * - 括号：可任意嵌套；
 * - 百分号后缀：50% = 0.5，200*10% = 20（仅作为后缀，不是取模）；
 * - 小数与大数（BigDecimal，无位数上限溢出问题）。
 *
 * 精度约定：
 * - 加、减、乘为精确运算；
 * - 除法使用 [MathContext.DECIMAL128]（34 位有效数字）；
 * - 最终结果四舍五入（HALF_UP）到小数点后最多 [RESULT_SCALE] 位（12 位）再去掉末尾 0，
 *   例如 1/3 → "0.333333333333"，2/3 → "0.666666666667"，(1/3)*3 → "1"。
 *
 * 任何失败（空表达式、超长、非法字符、括号不匹配、除以 0 等）都返回 [ToolOutcome.Fail]，
 * 不会抛异常。
 */
object CalculatorTool {
    /** 表达式长度上限。 */
    const val MAX_LENGTH = 200

    /** 结果保留的小数位数上限（超出部分 HALF_UP 舍入）。 */
    const val RESULT_SCALE = 12

    private val DIVISION_CONTEXT = MathContext.DECIMAL128

    fun calculate(expression: String): ToolOutcome {
        if (expression.isBlank()) return ToolOutcome.Fail("表达式不能为空")
        if (expression.length > MAX_LENGTH) {
            return ToolOutcome.Fail("表达式过长（最多 $MAX_LENGTH 个字符）")
        }
        return try {
            val value = Parser(expression, DIVISION_CONTEXT).parse()
            ToolOutcome.Ok(formatResult(value))
        } catch (e: CalculatorException) {
            ToolOutcome.Fail(e.message ?: "表达式格式错误")
        } catch (e: ArithmeticException) {
            ToolOutcome.Fail("计算失败：${e.message ?: "算术错误"}")
        } catch (e: StackOverflowError) {
            ToolOutcome.Fail("表达式嵌套过深")
        } catch (e: Exception) {
            ToolOutcome.Fail("计算失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun formatResult(value: BigDecimal): String {
        val rounded = value.setScale(RESULT_SCALE, RoundingMode.HALF_UP)
        if (rounded.signum() == 0) return "0"
        return rounded.stripTrailingZeros().toPlainString()
    }

    private class Parser(
        private val src: String,
        private val divisionContext: MathContext,
    ) {
        private var pos = 0

        fun parse(): BigDecimal {
            val value = parseExpression()
            skipSpaces()
            if (pos < src.length) {
                val c = src[pos]
                when {
                    c == ')' -> throw CalculatorException("括号不匹配：多余的 ')'")
                    c in '0'..'9' || c == '.' || c == '(' ->
                        throw CalculatorException("表达式格式错误：多余的字符 '$c'")
                    else -> throw CalculatorException("不支持的字符：'$c'")
                }
            }
            return value
        }

        private fun skipSpaces() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun peek(): Char = if (pos < src.length) src[pos] else '\u0000'

        private fun parseExpression(): BigDecimal {
            var value = parseTerm()
            while (true) {
                skipSpaces()
                when (peek()) {
                    '+' -> {
                        pos++
                        value = value.add(parseTerm())
                    }
                    '-' -> {
                        pos++
                        value = value.subtract(parseTerm())
                    }
                    else -> return value
                }
            }
        }

        private fun parseTerm(): BigDecimal {
            var value = parseUnary()
            while (true) {
                skipSpaces()
                when (peek()) {
                    '*' -> {
                        pos++
                        value = value.multiply(parseUnary())
                    }
                    '/' -> {
                        pos++
                        val divisor = parseUnary()
                        if (divisor.signum() == 0) throw CalculatorException("除数不能为 0")
                        value = value.divide(divisor, divisionContext)
                    }
                    else -> return value
                }
            }
        }

        private fun parseUnary(): BigDecimal {
            skipSpaces()
            return when (peek()) {
                '+' -> {
                    pos++
                    parseUnary()
                }
                '-' -> {
                    pos++
                    parseUnary().negate()
                }
                else -> parsePostfix()
            }
        }

        private fun parsePostfix(): BigDecimal {
            var value = parsePrimary()
            while (true) {
                skipSpaces()
                if (peek() == '%') {
                    pos++
                    value = value.movePointLeft(2)
                } else {
                    return value
                }
            }
        }

        private fun parsePrimary(): BigDecimal {
            skipSpaces()
            if (pos >= src.length) throw CalculatorException("表达式不完整")
            val c = src[pos]
            if (c == '(') {
                pos++
                val value = parseExpression()
                skipSpaces()
                if (peek() != ')') throw CalculatorException("括号不匹配：缺少 ')'")
                pos++
                return value
            }
            if (c in '0'..'9' || c == '.') return parseNumber()
            if (c == ')') throw CalculatorException("括号不匹配：多余的 ')'")
            if (c == '+' || c == '-' || c == '*' || c == '/' || c == '%') {
                throw CalculatorException("表达式不完整或格式错误：'$c' 前缺少操作数")
            }
            throw CalculatorException("不支持的字符：'$c'")
        }

        private fun parseNumber(): BigDecimal {
            val start = pos
            var digitsBefore = 0
            while (pos < src.length && src[pos] in '0'..'9') {
                pos++
                digitsBefore++
            }
            var digitsAfter = 0
            if (pos < src.length && src[pos] == '.') {
                pos++
                while (pos < src.length && src[pos] in '0'..'9') {
                    pos++
                    digitsAfter++
                }
            }
            val token = src.substring(start, pos)
            if (digitsBefore == 0 && digitsAfter == 0) {
                throw CalculatorException("数字格式错误：'$token'")
            }
            val normalized = when {
                token.startsWith(".") -> "0$token"
                token.endsWith(".") -> token.dropLast(1)
                else -> token
            }
            return try {
                BigDecimal(normalized)
            } catch (e: NumberFormatException) {
                throw CalculatorException("数字格式错误：'$token'")
            }
        }
    }
}
