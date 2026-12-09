package io.github.shuora.mybatissqlformatter

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * External-behavior tests for Mapper XML recognition (issue #9).
 *
 * The only observed behavior is the boolean classification of plain file text plus an optional
 * file name. Tests do not reach into PSI, Project, VFS or the detector's internal parsing;
 * malformed and non-XML inputs must return `false` and must never throw.
 */
@RunWith(Parameterized::class)
class MapperXmlDetectorTest(
    @Suppress("unused") private val caseName: String,
    private val text: String,
    private val fileName: String?,
    private val expected: Boolean,
) {

    @Test
    fun classifiesAsMapperXml() {
        val actual = MapperXmlDetector.isMapperXml(text, fileName)
        assertEquals("case '$caseName'", expected, actual)
    }

    companion object {
        private val MAPPER_DOCTYPE =
            """<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN"
              |  "http://mybatis.org/dtd/mybatis-3-mapper.dtd">""".trimMargin()

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun cases(): List<Array<Any?>> = listOf(
            // ---- true: real Mapper XML ----
            arrayOf<Any?>(
                "namespace-only-no-doctype",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<mapper namespace="com.example.mapper.UserMapper">
                |    <select id="selectById" resultType="User">
                |        SELECT id, name FROM users WHERE id = #{id}
                |    </select>
                |</mapper>
                """.trimMargin(),
                "UserMapper.xml",
                true,
            ),
            arrayOf<Any?>(
                "doctype-only-no-namespace",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |$MAPPER_DOCTYPE
                |<mapper>
                |    <select id="selectById" resultType="User">
                |        SELECT id FROM users WHERE id = #{id}
                |    </select>
                |</mapper>
                """.trimMargin(),
                "UserMapper.xml",
                true,
            ),
            arrayOf<Any?>(
                "doctype-and-namespace",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |$MAPPER_DOCTYPE
                |<mapper namespace="com.example.mapper.UserMapper">
                |    <select id="selectById" resultType="User">
                |        SELECT id FROM users WHERE id = #{id}
                |    </select>
                |</mapper>
                """.trimMargin(),
                "UserMapper.xml",
                true,
            ),
            arrayOf<Any?>(
                "namespace-with-single-quotes",
                """
                |<mapper namespace='com.example.mapper.UserMapper'>
                |    <select id="selectById" resultType="User">
                |        SELECT id FROM users WHERE id = #{id}
                |    </select>
                |</mapper>
                """.trimMargin(),
                "UserMapper.xml",
                true,
            ),

            // ---- false: counterexamples must be rejected ----
            arrayOf<Any?>(
                "empty-file",
                "",
                "UserMapper.xml",
                false,
            ),
            arrayOf<Any?>(
                "whitespace-only-file",
                "  \n\t  \r\n",
                "UserMapper.xml",
                false,
            ),
            arrayOf<Any?>(
                "non-xml-text",
                "SELECT id, name\nFROM users\nWHERE id = #{id}\nORDER BY name\n",
                "UserMapper.xml",
                false,
            ),
            arrayOf<Any?>(
                "malformed-xml-root-open-tag-never-closed",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<mapper namespace="com.example.mapper.UserMapper"
                |    <select id="selectById" resultType="User">
                |        SELECT id FROM users
                """.trimMargin(),
                "UserMapper.xml",
                false,
            ),
            arrayOf<Any?>(
                "root-project",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<project xmlns="http://maven.apache.org/POM/4.0.0">
                |    <modelVersion>4.0.0</modelVersion>
                |</project>
                """.trimMargin(),
                "pom.xml",
                false,
            ),
            arrayOf<Any?>(
                "root-html",
                """
                |<!DOCTYPE html>
                |<html lang="en"><body><p>hello</p></body></html>
                """.trimMargin(),
                "index.html",
                false,
            ),
            arrayOf<Any?>(
                "mapper-root-without-namespace-and-doctype",
                """
                |<mapper>
                |    <select id="selectAll" resultType="User">
                |        SELECT id, name FROM users
                |    </select>
                |</mapper>
                """.trimMargin(),
                "UserMapper.xml",
                false,
            ),
            arrayOf<Any?>(
                "mapper-root-with-blank-namespace",
                """
                |<mapper namespace="">
                |    <select id="selectAll" resultType="User">
                |        SELECT id FROM users
                |    </select>
                |</mapper>
                """.trimMargin(),
                "UserMapper.xml",
                false,
            ),
            arrayOf<Any?>(
                "spring-beans-xml",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<beans xmlns="http://www.springframework.org/schema/beans"
                |       xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
                |    <bean id="userMapper" class="com.example.mapper.UserMapper"/>
                |</beans>
                """.trimMargin(),
                "application-context.xml",
                false,
            ),
            arrayOf<Any?>(
                "mybatis-config-xml-uses-config-dtd",
                """
                |<!DOCTYPE configuration PUBLIC "-//mybatis.org//DTD Config 3.0//EN"
                |  "http://mybatis.org/dtd/mybatis-3-config.dtd">
                |<configuration>
                |    <environments default="development">
                |        <environment id="development">
                |            <transactionManager type="JDBC"/>
                |            <dataSource type="POOLED"/>
                |        </environment>
                |    </environments>
                |</configuration>
                """.trimMargin(),
                "mybatis-config.xml",
                false,
            ),
            arrayOf<Any?>(
                "mybatis-generator-configuration-xml",
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<!DOCTYPE generatorConfiguration PUBLIC
                |  "-//mybatis.org//DTD MyBatis Generator Configuration 1.0//EN"
                |  "http://mybatis.org/dtd/mybatis-generator-config_1_0.dtd">
                |<generatorConfiguration>
                |    <context id="mysql"/>
                |</generatorConfiguration>
                """.trimMargin(),
                "generatorConfig.xml",
                false,
            ),
            arrayOf<Any?>(
                "namespace-attribute-on-non-root-element",
                """
                |<configuration namespace="com.example.mapper.UserMapper">
                |    <settings/>
                |</configuration>
                """.trimMargin(),
                "mybatis-config.xml",
                false,
            ),
            arrayOf<Any?>(
                "mapper-doctype-but-root-is-not-mapper",
                """
                |$MAPPER_DOCTYPE
                |<configuration>
                |    <settings/>
                |</configuration>
                """.trimMargin(),
                "mybatis-config.xml",
                false,
            ),
        )
    }
}
