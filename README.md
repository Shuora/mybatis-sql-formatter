# Mybatis SQL Formatter

一个零配置的 IntelliJ Platform 插件：对 MyBatis Mapper XML 整文件套用 IDEA 自己的 XML 与 SQL Code Style。插件挂在标准 **Reformat Code** 动作上，没有设置页、没有自有快捷键，也不引入第二套排版配置。

| 项 | 值 |
| --- | --- |
| Plugin id | `io.github.shuora.mybatissqlformatter` |
| Version | `0.6.0` |
| 兼容 IDE | IntelliJ IDEA 2018.1+（`since-build=181`）Community / Ultimate；单产物覆盖 181–262+ |
| License | [Apache License 2.0](LICENSE) |
| 详细说明 | [`docs/usage.md`](docs/usage.md) |

## 前置条件

- **IntelliJ IDEA 2018.1 或更新（Community / Ultimate）**。
- **SQL 排版需要 Database Tools and SQL 插件**：IDEA Ultimate 自带；Community 版没有该插件，插件仍可安装，但只排版 XML 标签、SQL 文本保持原样。
- 插件不连接数据库；SQL 方言只影响排版规则（关键字大小写、逗号位置等）。

## 安装

**从源码打包安装：**

```bash
./gradlew buildPlugin
```

产物：`build/distributions/mybatis-sql-formatter-0.6.0.zip`。在 IDEA 中打开 `Settings | Plugins` → 齿轮 ⚙ → **Install Plugin from Disk...**，选择该 zip 并按提示重启 IDE。

**源码运行（开发者预览）：**

```bash
./gradlew runIde
```

启动一个装载了本插件的临时 IDEA 实例，与日常工作 IDE 隔离。

## 快速开始

1. 安装插件并重启，打开一个 Mapper XML：根元素为 `<mapper>`，且带 mapper DOCTYPE（`-//mybatis.org//DTD Mapper 3.0//EN` 或 `mybatis-3-mapper.dtd`）或非空 `namespace`。
2. 如同时使用 MyBatisCodeHelperPro，先按[与 MBC 共存](#与-mybatiscodehelperpro-共存)把它的 formatter 设为 `No formatter`。
3. 触发 **Code | Reformat Code**（默认 Ctrl+Alt+L，键位跟随 Keymap）。

输入：

```xml
<mapper namespace="com.example.UserMapper">
<select id="selectByAge" resultType="User">
SELECT id, user_name, age FROM user
WHERE age &gt; #{minAge}
<if test="name != null">AND user_name LIKE #{name}</if>
ORDER BY id DESC
</select>
</mapper>
```

输出（结构示意；关键字大小写、逗号位置以你的 Code Style 与 SQL 方言为准）：

```xml
<mapper namespace="com.example.UserMapper">
    <select id="selectByAge" resultType="User">
        SELECT id,
               user_name,
               age
        FROM user
        WHERE age &gt; #{minAge}
        <if test="name != null">
            AND user_name LIKE #{name}
        </if>
        ORDER BY id DESC
    </select>
</mapper>
```

只响应**显式**触发的 Reformat Code（快捷键或 Code 菜单），不挂钩保存时格式化、提交前格式化。

## 与 MyBatisCodeHelperPro (MBC) 共存

适用 MBC **3.7.3+**：

1. 在 MBC 自己的设置里把 formatter 从 `Plugin formatter` 改为 **`No formatter`**，避免 MBC 的 XML formatter 接管 Mapper XML 的格式化。
2. 本插件不改动 MBC 的补全、跳转与代码生成，MBC Pro 授权功能不受影响。

## 支持范围

| 范围 | 行为 |
| --- | --- |
| 整文件 Mapper XML | XML 层：标签缩进、属性换行、标签间空行（`Code Style \| XML`） |
| 纯 SQL 语句 | SQL 层：关键字大小写、换行、对齐、逗号位置（`Code Style \| SQL`） |
| 动态标签 | `<if>` `<where>` `<set>` `<trim>` `<foreach>` `<choose>/<when>/<otherwise>` `<selectKey>` |
| `<include>` + `<property>` | 原样保留，不解析、不内联 `<sql>` 片段 |
| CDATA | 整节原样复制，内部 SQL 不参与排版 |
| 实体 / DOCTYPE / OGNL / 属性值 | 往返安全，字节守恒 |
| `<sql>` 片段 | 列清单可包裹为 `SELECT ... FROM dual` 排版；完整语句或 WHERE 切片原样保留 |
| 选区 | 以与选区相交的最小完整元素为单位格式化 |

不处理或降级的情况：

- **注解里的 SQL**（Java Mapper 接口的 `@Select` 等）：只处理 Mapper XML。
- **`<bind>`、语句体内的 XML 注释、未注册标签、嵌套不平衡、未闭合 CDATA**：整条语句原样保留，不做部分写入。
- **批量 / 多文件格式化**：一次只处理当前文件或选区，没有保存时、提交前触发。

## 常见问题

- **触发后没有反应**：确认文件满足 Mapper XML 识别规则（`<mapper>` 根 + mapper DOCTYPE 或非空 `namespace`），文件非只读且已在编辑器中打开；文件名不影响判定。
- **XML 排了，SQL 没动**：确认已安装 Database Tools and SQL 插件（Community 没有）；确认 `Code Style | SQL` 配置了方言（未配置时回退 `Generic`）；确认语句不包含上面列出的不支持结构。
- **第二次 Reformat Code 没有变化**：正常现象，输出是幂等的。
- **结果与预期不同**：排版规则完全来自 IDEA 的 `Code Style | XML` 与 `Code Style | SQL`，本插件不覆盖任何设置。
- **撤销**：一次 Reformat Code 对应一个撤销步骤；失败或取消时文档保持原样，绝不部分写入。

## 开发者命令

```bash
./gradlew build         # 编译 + 测试 + 常规校验
./gradlew test          # 跑测试
./gradlew runIde        # 启动临时 IDEA 实例
./gradlew buildPlugin   # 打包插件 zip
./gradlew verifyPlugin  # Plugin Verifier 兼容性校验（不随 build 执行）
```

Windows 使用 `gradlew.bat`。

## 文档

- [`docs/usage.md`](docs/usage.md)：完整使用说明、支持/不支持口径与排查细节。
- [`docs/adr/`](docs/adr/)：架构决策记录。
- [`GLOSSARY.md`](GLOSSARY.md)：术语表。