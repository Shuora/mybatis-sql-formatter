# 测试 seam：纯函数 golden 宿主 + 平台 light fixture 集成宿主

spec #1 定义了两条 seam：纯函数 `MapperXmlFormatter.format`，以及平台 `BasePlatformTestCase` 集成测试。issue #3 落地两套测试骨架时必须固定最终形状：平台 formatter 与 `CodeStyleSettings` 能否脱离 Project 在纯 JUnit 里运行；样式如何进入格式化；SQL 能力缺失时如何降级。后续所有格式化 ticket 都依赖这个形状，不再重新推导。

## 背景与约束

- 平台 XML / SQL formatter 基于 PSI 与 Project：`CodeStyleManager.reformat` / `Formatter` 作用于 `PsiElement`，由 Project 级服务驱动，不能在没有 Project 的纯函数里调用。
- `CodeStyleSettings` 的缺省值可以脱离 Project 构造，但“当前项目”的样式与各语言自定义样式（XML；SQL 属于 Database 插件）属于平台世界。本机本地 IC 发行版没有 Database 插件，SQL Code Style 与 SQL formatter 在本机不可用。
- 测试只测外部行为：给定文本和样式配置断言输出文本；不断言临时文件路径、PSI block 结构或回填实现。

## 决策

1. **纯函数 seam 保持 IDE-free**：`MapperXmlFormatter.format(text: String, xmlStyle: XmlCodeStyle, sqlStyle: SqlCodeStyle): String`，包根 `io.github.shuora.mybatissqlformatter`，样式快照放在 `io.github.shuora.mybatissqlformatter.style`。函数内部不出现 Project、PSI、`CodeStyleSettings`、平台 formatter 或服务查找；输入输出都是普通字符串，样式是不可变快照。
2. **样式在边界层拷贝成快照**：入口层（ReformatCode 入口、后续集成测试）持有 Project，从当前 `CodeStyleSettings` 读取 Code Style | XML、Code Style | SQL 与 SQL 方言，把需要的值拷贝进 `XmlCodeStyle` / `SqlCodeStyle` 快照，再调用纯函数。临时 XML / SQL 文档的平台格式化（见 ADR-0002 两层排版）都在边界层完成，Project 显式传入；纯函数不反查 Project。
3. **golden 测试宿主是纯 JUnit**：`src/test/testData/golden/<case>/{input.xml,expected.xml}`，逐字符比较；失败消息报告双方长度、首个失配字符偏移与统一 diff。期望输来自版本库中签入的 golden 文件，不由格式化结果重算。平台 light fixture 只作为集成 seam 宿主：配置样式、打开 Mapper XML、触发 ReformatCode、断言 Document 文本；非 Mapper no-op 与幂等断言也在这里。
4. **SQL 降级**：没有 Database 插件时，边界层传 `SqlCodeStyle(dialect = "Generic")`，SQL Layer 原样透传；生产代码不得链接 `com.intellij.database`；方言解析失败回退 Generic。
5. 快照字段随后续格式化 ticket 的需要扩充，每个字段带默认值，保证快照构造显式且向后兼容。

## 拒绝的替代

- 把 `CodeStyleSettings` 或 Project 传进纯 `format`：破坏纯函数 seam，迫使 golden 测试依赖平台生命周期，并把文本比较耦合到 PSI。
- 在纯 JUnit golden 测试里跑真实平台 formatter：formatter 绑定 Project / PSI，纯 JUnit 环境拿不到。

## 后果与未决

- 后续 `format` 签名固定为上述三参纯函数；样式新增维度只扩快照字段，不改 seam 形状。
- 临时文档 formatter 的具体 API、线程要求、方言解析细节，仍由 spike ticket（临时 XML、临时 SQL、事务 / 性能）验证；本 ADR 不预设 API。
- 本机未验证：纯 JUnit 中独立构造 `CodeStyleSettings` 能否取得可用的 XML 自定义样式。因为纯 seam 从不读 `CodeStyleSettings`，该答案不影响纯函数测试。SQL 设置 / formatter 行为待 Database 插件可用或对应 spike 验证。

Status: accepted
