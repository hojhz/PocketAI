package com.pocketmoe.app.core.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CalculatorToolTest {
    private fun value(expression: String): String {
        val outcome = CalculatorTool.calculate(expression)
        assertTrue("expected Ok for <$expression> but was $outcome", outcome is ToolOutcome.Ok)
        return (outcome as ToolOutcome.Ok).text
    }

    private fun error(expression: String): String {
        val outcome = CalculatorTool.calculate(expression)
        assertTrue("expected Fail for <$expression> but was $outcome", outcome is ToolOutcome.Fail)
        return (outcome as ToolOutcome.Fail).message
    }

    @Test fun precedenceAndAssociativity() {
        assertEquals("7", value("1+2*3"))
        assertEquals("26", value("2*3+4*5"))
        assertEquals("7", value("10-6/2"))
        assertEquals("5", value("1+2*3-4/2"))
        assertEquals("4", value("8-3-1"))
        assertEquals("1", value("24/3/8"))
    }

    @Test fun parentheses() {
        assertEquals("14", value("2*(3+4)"))
        assertEquals("81", value("(23*7+1)/2"))
        assertEquals("21", value("(1+2)*(3+4)"))
        assertEquals("9", value("((1+2))*3"))
        assertEquals("2", value("((((1+1))))"))
    }

    @Test fun unarySigns() {
        assertEquals("-3", value("-5+2"))
        assertEquals("-7", value("-(5+2)"))
        assertEquals("-6", value("3*-2"))
        assertEquals("5", value("--5"))
        assertEquals("7", value("+7"))
        assertEquals("-0.5", value("-50%"))
        assertEquals("2", value("6/- -3"))
    }

    @Test fun percentSuffix() {
        assertEquals("0.5", value("50%"))
        assertEquals("0.23", value("23%"))
        assertEquals("20", value("200*10%"))
        assertEquals("1", value("50%+50%"))
        // 百分号只作为后缀（100+10% = 100 + 0.1），不是"加百分之十"
        assertEquals("100.1", value("100+10%"))
        assertEquals("20", value("(100+100)*10%"))
        assertEquals("0.005", value("50%%"))
    }

    @Test fun decimals() {
        assertEquals("0.3", value("0.1+0.2"))
        assertEquals("3", value("1.5*2"))
        assertEquals("1", value(".5+.5"))
        assertEquals("5", value("5."))
        assertEquals("2.5", value("1.25/0.5"))
        assertEquals("0.01", value("0.1*0.1"))
    }

    @Test fun bigNumbers() {
        assertEquals("1" + "0".repeat(21), value("999999999999999999999+1"))
        assertEquals("1999999999999999999998", value("999999999999999999999*2"))
        assertEquals(
            "1" + "0".repeat(40),
            value("100000000000000000000*100000000000000000000"),
        )
        assertEquals("999999999999999999999", value("1" + "0".repeat(21) + "-1"))
    }

    @Test fun divisionPrecisionIsLimitedToTwelveDecimals() {
        // 除法使用 MathContext.DECIMAL128（34 位有效数字），最终结果 HALF_UP 到小数点后 12 位。
        assertEquals("0.333333333333", value("1/3"))
        assertEquals("0.666666666667", value("2/3"))
        assertEquals("0.142857142857", value("1/7"))
        assertEquals("3.333333333333", value("10/3"))
        assertEquals("3.142857142857", value("22/7"))
        assertEquals("0.125", value("1/8"))
        // 只在最后一步舍入：中间除法保持 DECIMAL128 精度
        assertEquals("1", value("(1/3)*3"))
        assertEquals("2", value("(2/3)*3"))
        assertEquals("6", value("(1/3)*18"))
    }

    @Test fun resultFormatting() {
        assertEquals("0", value("0"))
        assertEquals("0", value("0.0"))
        assertEquals("0", value("5-5"))
        assertEquals("2", value("4/2"))
        assertEquals("-2.5", value("-5/2"))
        assertEquals("0.333333333333", value("0.3333333333330"))
        assertEquals("0.000000000001", value("0.0000000000005"))
        assertEquals("0", value("1/10000000000000"))
    }

    @Test fun divisionByZeroFails() {
        assertTrue(error("1/0").contains("除数不能为 0"))
        assertTrue(error("1/(2-2)").contains("除数不能为 0"))
        assertTrue(error("0/0").contains("除数不能为 0"))
        assertTrue(error("5/0.0").contains("除数不能为 0"))
    }

    @Test fun emptyAndWhitespaceFail() {
        assertEquals("表达式不能为空", error(""))
        assertEquals("表达式不能为空", error("   \n\t "))
    }

    @Test fun illegalCharactersFail() {
        assertTrue(error("abc").contains("不支持的字符"))
        assertTrue(error("1+abc").contains("不支持的字符"))
        assertTrue(error("sqrt(4)").contains("不支持的字符"))
        assertTrue(error("2^3").contains("不支持的字符"))
        assertTrue(error("\$1+1").contains("不支持的字符"))
        assertTrue(error("1;2").contains("不支持的字符"))
        assertTrue(error("1+1; import os").contains("不支持的字符"))
        assertTrue(error("1e3").contains("不支持的字符"))
        assertTrue(error("1,000").contains("不支持的字符"))
        assertTrue(error("３+１").contains("不支持的字符"))
    }

    @Test fun malformedExpressionsFail() {
        assertTrue(error("1+").contains("表达式不完整"))
        assertTrue(error("1+*2").contains("缺少操作数"))
        assertTrue(error("*2").contains("缺少操作数"))
        assertTrue(error("2**3").contains("缺少操作数"))
        assertTrue(error("%5").contains("缺少操作数"))
        assertTrue(error(".").contains("数字格式错误"))
        assertTrue(error("1..2").contains("多余"))
        assertTrue(error("1 2").contains("多余"))
        assertTrue(error("2(3+4)").contains("多余"))
    }

    @Test fun bracketsMustBalance() {
        assertTrue(error("(1+2").contains("括号不匹配"))
        assertTrue(error("1+2)").contains("括号不匹配"))
        assertTrue(error("((1+2)").contains("括号不匹配"))
        assertTrue(error("(1+2))").contains("括号不匹配"))
        assertTrue(error("()").contains("括号不匹配"))
    }

    @Test fun lengthLimit() {
        val atLimit = "1" + "+1".repeat(99) // 199 个字符
        assertEquals("100", value(atLimit))
        val exactlyMax = " $atLimit" // 正好 200 个字符
        assertEquals(200, exactlyMax.length)
        assertEquals("100", value(exactlyMax))
        val tooLong = atLimit + "+1" // 201 个字符
        assertTrue(error(tooLong).contains("过长"))
        assertTrue(error("1".repeat(201)).contains("过长"))
    }

    @Test fun whitespaceAndDeepNestingAreTolerated() {
        assertEquals("81", value(" ( 23 * 7 + 1 ) / 2 "))
        assertEquals("7", value("\t1\n+\r2 * 3 "))
        val deep = "(".repeat(90) + "1+1" + ")".repeat(90) // 183 个字符
        assertTrue(deep.length <= CalculatorTool.MAX_LENGTH)
        assertEquals("2", value(deep))
    }

    @Test fun neverThrows() {
        val inputs = listOf(
            "",
            " ",
            "1/0",
            "(",
            ")",
            "((((((",
            "1+",
            "abc",
            "1;2;3",
            "1/0.0",
            ".".repeat(20),
            "1)".repeat(50),
            "(".repeat(150),
            "\u0000",
            "1\u0000+1",
        )
        for (input in inputs) {
            val outcome = CalculatorTool.calculate(input)
            assertTrue(
                "expected Ok or Fail for <$input>",
                outcome is ToolOutcome.Ok || outcome is ToolOutcome.Fail,
            )
        }
    }
}
