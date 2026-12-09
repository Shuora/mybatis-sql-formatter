# Token 锚定的回填：序列对齐、失败即原样、不做部分写入

格式化临时文档与源文档是两份文本，行号和字符偏移在重排后必然漂移；回填不能锚在偏移上（ADR-0002 已要求"回填以 token 序列为锚点"）。ADR-0004 把核心逻辑限定为 IDE-free 纯函数：回填工具同样不碰 Project / PSI / `CodeStyleSettings`，输入输出都是普通字符串。本 ADR 记录 token 锚定的对齐规则、受保护清单与失败策略。

Status: accepted

## 决策

1. **对齐单位是有序 token 序列，不是行号、偏移或元素序号之外的位置。** 原片段 token 序列与格式化片段 token 序列按位置一一配对：重复 token 按文档顺序 first-to-first 锚定。对齐通过的条件是三者同时成立：token 数量相同、同类、文本逐字符相同。任一不满足即判定锚定失败。

2. **受保护 span 逐字符比对，失败即 `PROTECTED_SPAN_MISMATCH`：** `#{...}` / `${...}` 占位符整体、CDATA 整体、XML 注释整体、引号包裹的属性值（OGNL 表达式与 SQL 字符串字面量）、XML 实体引用（`&lt;` 等）。这些内容被改写（占位符参数名变化、OGNL 条件变化、CDATA 正文变化、实体被解码、`refid` 变化等）一律失败。

3. **其余 token 为普通锚点：** 标签名、属性名、标识符 / 关键字、数字、标点。普通 token 文本不一致判 `TOKEN_TEXT_MISMATCH`；种类不一致（如占位符变成 `?`）判 `TOKEN_KIND_MISMATCH`；数量不一致判 `TOKEN_COUNT_MISMATCH`。

4. **回填只换空白，不换 token 文本。** 成功时输出 = 原片段的首尾空白 + 原片段的 token 原文 + 格式化片段的 token 间空白；token 文本永远取自原片段，绝不采用格式化片段里的 token 文本。片段首尾空白属于外围文档边界，保留原样；被采用的 token 间空白按原片段的主流行尾（LF / CRLF）归一化。

5. **失败默认是"什么都不写"，不允许部分写入。** 返回类型化结果：`Success(text, originalText)` 或 `Failure(reason, tokenIndex, expected, actual, message, originalText)`；`Failure.originalText` 就是未改动的原文。调用方要么把 `Success.text` 作为一个整体替换区域，要么保持原样；不存在把格式化片段的某一片切片写回文档的路径。需要异常风格的调用方可走 `requireBackfill`，它抛类型化的 `BackfillMismatchException`，异常上仍可取回 `Failure`。

6. **当前匹配是严格文本相等。** SQL Layer 后续可能合法地改变关键字大小写等，届时可通过显式传入的比较器对普通 WORD token 放宽；在那之前，任何 token 文本变化都失败安全，而不是猜测性回填。

## 拒绝的替代

- **按行号或字符偏移回填**：格式化后偏移漂移，临时文档与源文档结构也不同；直接违反 ADR-0002 的锚点要求。
- **模糊 / 最长匹配对齐**：重复或相似 token 上可能对错位置，把格式化文本写到错误位置；宁可失败原样，也不做猜测性对齐。
- **失败时尽量回填能对齐的部分**：构成部分写入，违反 spec #1 Boundary Rules"格式化整体失败时文档不发生部分写入；要么完整应用，要么保持原样"。
- **默认放宽 token 文本比较（忽略大小写、忽略内容）**：会掩盖占位符 / OGNL / CDATA 被改写的语义事故；放宽必须由 SQL Layer 显式声明。

## 后果与未决

- 工具是纯文本 / 词法层，不解析 MyBatis 语义；`<include>` 只作为不透明标签整体锚定，不展开、不跨文件解析。
- 占位符按花括号平衡扫描；属性值按引号配对扫描；未闭合的引号 / 占位符按读到的结尾截断处理，这类输入本身不属于良构 Mapper XML。
- 标签属性顺序被改变、标签被重命名、token 被增删重排都会失败；这是安全底线，不是待修缺陷。
- 文档级应用（在 `WriteCommandAction` 内替换区域、失败后每文件每类原因只提示一次、撤销粒度）由后续 ReformatCode 入口 ticket 负责；本工具只产出待应用文本与校验结果。
