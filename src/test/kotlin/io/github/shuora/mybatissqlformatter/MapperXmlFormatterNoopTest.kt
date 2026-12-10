package io.github.shuora.mybatissqlformatter

import io.github.shuora.mybatissqlformatter.style.SqlCodeStyle
import io.github.shuora.mybatissqlformatter.style.XmlCodeStyle
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Coexistence guarantee (issue #9, spec #1 stories 24-25): when the input is not recognized as a
 * MyBatis Mapper XML, `MapperXmlFormatter.format` is a strict no-op — the returned text is
 * character-for-character identical to the input, including whitespace, line endings and
 * malformed fragments; it must not throw or normalize anything.
 */
class MapperXmlFormatterNoopTest {

    private val formatter = MapperXmlFormatter()
    private val xmlStyle = XmlCodeStyle()
    private val sqlStyle = SqlCodeStyle()

    @Test
    fun nonMapperInputsAreReturnedUnchangedCharacterByCharacter() {
        val cases = listOf(
            "empty" to "",
            "whitespace-only" to "  \n\t  ",
            "plain-sql-text" to "SELECT id, name FROM users WHERE id = #{id}\n",
            "plain-xml-project" to """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<project xmlns="http://maven.apache.org/POM/4.0.0">
                |    <modelVersion>4.0.0</modelVersion>
                |</project>
                """.trimMargin(),
            "mapper-looking-but-no-namespace" to """
                |<mapper>
                |    <select id="selectAll" resultType="User">SELECT id FROM users</select>
                |</mapper>
                """.trimMargin(),
            "spring-beans" to """
                |<beans xmlns="http://www.springframework.org/schema/beans">
                |    <bean id="userMapper" class="com.example.mapper.UserMapper"/>
                |</beans>
                """.trimMargin(),
            "malformed-xml" to """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<mapper namespace="com.example.mapper.UserMapper"
                |    <select id="selectById"
                """.trimMargin(),
        )

        for ((name, input) in cases) {
            val output = formatter.format(input, xmlStyle, sqlStyle)
            assertEquals("case '$name' must be a no-op", input, output)
        }
    }

    @Test
    fun nonMapperInputWithCrlfKeepsEveryCarriageReturn() {
        val input =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\r\n" +
                "<beans xmlns=\"http://www.springframework.org/schema/beans\">\r\n" +
                "    <bean id=\"userMapper\"/>\r\n" +
                "</beans>\r\n"

        val output = formatter.format(input, xmlStyle, sqlStyle)

        assertEquals(input, output)
    }
}
