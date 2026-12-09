# 现有 MyBatis 格式化插件调研

> 调研日期：2026-12-09
> 对象：MyBatisCodeHelperPro 3.7.3+2321（Marketplace Edition）、MybatisX master（Apache-2.0）
> 方法：解包插件 jar 读 `plugin.xml` 与字节码；克隆 MybatisX 源码

## 结论

1. 两个插件都注册了 XML 语言的 `lang.formatter`，而该扩展点对一种语言只生效一个 builder。两者同时安装时，`order` 决定谁赢，输的一方格式化能力整体失效。
2. 再写第三个 formatter 插件去抢 `lang.formatter` 是最差方案：要么全局接管所有 XML，要么被前两者按 `order` 压死。
3. MyBatisCodeHelperPro（下称 MBC）3.7.3 的格式化器设置只剩 `Plugin formatter` / `No formatter`；`IDEA default formatter` 是遗留值，会被迁移为 `No formatter`。所以“把 MBC 切到 IDEA 默认格式化”在当前版本不存在。
4. 但 MBC 的 `No formatter` 并不是“交给 IDE”，而是通过 `LanguageFormattingRestriction` 把整个 Mapper XML 的格式化禁掉。选它会让 Ctrl+Alt+L 失效。
5. 可行的共存路径：新插件不注册 formatter，只注册 `postFormatProcessor`，在既有格式化管线跑完之后，按 statement 元素整体重写 SQL 文本。MBC 保持 `Plugin formatter`。

## MyBatisCodeHelperPro 3.7.3

包内 `lib/instrumented-MyBatisCodeHelper-Pro241-3.7.3+2321.jar`，`META-INF/plugin_database.xml`（仅在 Database 插件存在时加载）：

```xml
<lang.formatter language="XML"
                implementationClass="com.ccnode.codegenerator.U.u"/>
<formatting.injectedOptions implementation="com.ccnode.codegenerator.U.l"/>
<lang.formatter.restriction implementation="com.ccnode.codegenerator.U.j"/>
```

- `U.u implements CustomFormattingModelBuilder`。`isEngagedToFormat(element)` = 格式化器未禁用 && 文件是 MyBatis XML。因此它只接管 Mapper XML，不影响其他 XML。
- `U.l implements InjectedFormattingOptionsProvider`。`shouldDelegateToTopLevel(file)` = 格式化器未禁用 && 注入文件是 SQL && 顶层文件是 MyBatis XML → `TRUE`，即 SQL 注入片段交回宿主（MBC 自己的 XML 模型）处理。
- `U.j implements LanguageFormattingRestriction`。`isFormatterAllowed(element)` 在“格式化器已禁用 && 顶层文件是 MyBatis XML”时返回 `false`，结果是整个文件的格式化被平台拒绝。
- 动作 `MybatisReformatCurrentStatement` 使用 `use-shortcut-of="ReformatCode"` 抢占 Ctrl+Alt+L；内部执行 `new ReformatCodeProcessor(project, file, tagRange, false).run()`，仍走标准格式化管线。
- 设置模型 `Profile.useformatter`；`isFormatterDisabled()` 只判断 `"No formatter"`。设置界面只添加 `Plugin formatter`、`No formatter` 两项。
- 依赖声明里 `com.intellij.database` 是 `optional="true"`，SQL 注入通过 `multiHostInjector` 注册。

## MybatisX

`src/main/resources/META-INF/plugin.xml`：

```xml
<lang.formatter language="XML" order="first"
                implementationClass="...format.ide.MybatisMapperXmlFormattingModelBuilder"/>
<postFormatProcessor implementation="...format.ide.MybatisSqlPostFormatProcessor"/>
<action id="mybatisx.formatSql" ... text="Format SQL (MyBatisX)"/>
```

- 自带格式化引擎：`format/` 包 32 个文件、约 7.8k 行，含 lexer、dialect、engine、MyBatis 扫描器与 `.sqlformat` 配置加载；不读取 IDEA 的 SQL code style。
- `MybatisMapperXmlFormattingModelBuilder` 包装平台 XML 模型，把 `<select>/<insert>/<update>/<delete>/<sql>` 变成原子 block，防止平台 XML formatter 先改写标签内部。
- `MybatisSqlPostFormatProcessor` 在格式化后整体替换 statement 元素文本；只处理 Mapper XML 与 `@Select` 等注解，且在实时模板/粘贴/补全等命令下跳过。

## 平台扩展点事实

- `com.intellij.lang.formatter` 对应单个 `FormattingModelBuilder`；`LanguageFormatting.forContext` 先遍历所有 `LanguageFormattingRestriction`，任一返回 `false` 就直接没有 formatter；然后按 `order` 找第一个 `CustomFormattingModelBuilder.isEngagedToFormat == true` 的 builder，否则退回该语言的默认 builder。
- `com.intellij.postFormatProcessor` 是公开扩展点，`PostFormatProcessor.processText(PsiFile, TextRange, CodeStyleSettings)` 在格式化完成后调用，可以改文档。
- SQL 语言与 `CodeStyle | SQL` 设置只存在于 Ultimate 的 Database Tools and SQL 插件；Community 版没有。

## 对本项目的约束

1. 不注册 `lang.formatter`，避免与 MBC / MybatisX 三方竞争。
2. 不改 MBC 的格式化器设置；保持 `Plugin formatter`，让标准管线保持可用。
3. 以单个 statement 元素为单位整体重写，不依赖 XML formatter 对标签内部的处理细节。
4. 零配置：格式化时读取当前项目的 SQL code style，不引入第二套配置。
5. 借用 IDEA SQL formatter 时，必须解决它不认识 `<if>/<where>/<foreach>` 的问题；纯 SQL 与动态 SQL 要分开处理。

## 待验证（spike）

- MBC 动作路径（`ReformatCodeProcessor`）下，第三方 `postFormatProcessor` 是否稳定执行；MBC 的 `LanguageFormattingRestriction` 在 `Plugin formatter` 模式下返回 `true`，理论上不拦截。
- 用临时 `.sql` 文件 + `CodeStyleManager.reformat` 是否能完整遵守 `Settings | Editor | Code Style | SQL | General`（含方言覆盖）。
- 骨架 SQL（把 `<where>` 换成 `WHERE`、`<if>` 换成块注释标记、`#{}` 换成 `?`）经 IDEA 格式化后，能否按 token 序列把空白准确回填到原始文本。
- 同一文件连续格式化两次是否幂等。
