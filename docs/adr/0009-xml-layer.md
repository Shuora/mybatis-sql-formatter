# XML Layer: whole-file XML layout behind the pure seam, SQL Islands preserved as tokens

Issue: #13（parent #1，spec “Two-Layer Formatting → XML Layer”）
Status: accepted
日期：2026-12-09 ｜ worktree：`/home/shuora/.cache/msf-agent/wt/t13` ｜ 分支：`ticket/13-xml-layer`
上游：ADR-0002（两层排版）、ADR-0004（测试 seam）、ADR-0006（token 锚定回填）、ADR-0008（格式化事务）；spike #5（临时 XML 文档）、spike #7（实体 / CDATA / DOCTYPE 往返）

## 背景与约束

- 纯 seam `MapperXmlFormatter.format(text, xmlStyle, sqlStyle): String` 必须保持 IDE-free（ADR-0004 §1）：内部不出现 Project、PSI、`CodeStyleSettings`、平台 formatter 或服务查找；输入输出是普通字符串。
- 平台 XML formatter 绑定 Project / PSI（`CodeStyleManager.reformat`），不能在纯函数里调用；spike #5 已验证：把片段包进根标签不是 `<mapper>` 的临时 `<root>`  detached 文档，平台 XML formatter 产出的缩进、注释位置、标签间空行、属性布局与真实 Mapper XML 逐字符一致。
- spike #7 固定了往返不变量：prolog（XML 声明、`<!DOCTYPE ...>` 含内部子集）不进临时文档、不进回填区域；实体不 decode / 不双重转义；CDATA 整体逐字符；锚定失败即整段原样，不做部分写入。
- 本票只做 XML 层：标签、属性、标签间空行、注释、嵌套 Boundary Tag 的 XML 布局；SQL Island 内部的大小写、逗号、SQL 缩进归 SQL Layer（#14），本票不改写。

## 决策

### 1. 分层位置：纯编排 + 注入宿主，平台依赖只存在于宿主接口

XML Layer 的生产代码是 `xml/XmlLayerFormatter`（internal，纯文本编排），由 seam 类 `MapperXmlFormatter` 持有；平台格式化通过新的边界 seam `xml/XmlFragmentHost` 注入：

```kotlin
fun interface XmlFragmentHost {
    /** 格式化 Mapper 根标签之间的 body 片段；平台不可用 / 失败返回 null，调用方保持原样。 */
    fun formatFragment(fragment: String): String?
}
```

- 纯核心不 import 任何 `com.intellij.*`；`MapperXmlFormatter` 构造器接受可选 `xmlHost: XmlFragmentHost?`（#14 引入的可选 SQL collaborator 与之并列，见 §1.5），两个 collaborator 都缺省时保持 #13 之前的透传行为，纯 JUnit golden 与既有 no-op 测试不依赖平台生命周期。
- 生产宿主 `xml/PlatformXmlFragmentHost(project)` 适配既有 `TempXmlFragmentFormatter`（#5）：在临时 `<root>` detached 文档上跑 `CodeStyleManager.reformat`，返回格式化后的 inner fragment；任何 `Throwable` 降级为 `null`，不抛过 seam。
- 样式规则全部来自平台当前 `Code Style | XML`：宿主每次调用实时解析项目当前设置，不跨次缓存；本插件不注册 `lang.formatter`、不新增插件配置页面、不自造缩进 / 属性换行 / 空行规则。

### 1.5 与 SQL Layer 的组合顺序：SQL 先、XML 后

按 ADR-0010 §5 固定：检测器闸门之后 SQL 步先在源文本上重排 island，XML 步随后在 SQL 步输出上落整文件 XML 骨架，seam 内组合等价于 `xmlLayer(sqlLayer(text))`。本票不实现 SQL collaborator；合并 integration 后两个可选 collaborator 共存于 `MapperXmlFormatter.format` 的同一插入点。顺序若需调换，只改该插入点的包裹顺序，两个编排器本身不变；先 SQL 后 XML 的理由与锚定约束见 `notes/13-xml-layer.md` §组合规则。

### 2. 编排管线（单一插入点，顺序固定）

1. **Mapper 门**：`MapperXmlDetector` 判定为负 → 原文逐字符返回（#9 不变量不变）。
2. **区域切分**：`MapperDocument.parse` 把文档切成不透明前缀（prolog + 根标签之前的全部空白）、根开标签、body 片段、根闭标签、尾部；切不出可锚定区域的畸形文档保持原样。
3. **宿主格式化**：`host.formatFragment(body)`；宿主缺失、返回 `null` 或抛异常 → 保持原文档。
4. **token 锚定回填**：`TokenAnchoredBackfill.backfill(originalBody.trim(), formattedBody.trim())`（#11）。对齐通过时，格式化片段只贡献空白（token 间 gap + 片段首尾空白），每个 token 文本——SQL 词法单元、占位符、属性值、CDATA、注释、实体——都取自原文；任一锚定失败（数量 / 种类 / 文本 / 受保护 span 不一致）→ 整份原文档返回，不回填格式化片段的任何切片。
5. **重组**：前缀、根开 / 闭标签、尾部按原样拼回回填后的 body；采用的空白按原 body 主流行尾（LF / CRLF）归一化。

片段首尾空白与 #11 区域回填策略的差别：#11 的“片段首尾空白属于外围文档边界、保留原文”针对的是被替换的区域；#13 重组的是整份文档，body 片段位于根标签内部，因此首子元素缩进与闭标签前换行采用格式化片段的首尾空白，而不是源码首尾空白。

### 3. SQL Island 保留：token 文本原样，空白跟随 XML 规则

- XML Layer 不解析 SQL、不调用 SQL formatter、不抽取 Island。Statement Element 内的 SQL 文本以原始 token 文本进入输出；XML formatter 不允许改写 token 文本——若平台侧改写了（关键字大小写、字面量、占位符），回填判锚定失败、整段原样（ADR-0006 失败安全）。
- **文本内容空白的决定**：Statement Element 体内的 SQL 行属于 XML 文本节点。本票选择跟随平台 XML formatter 的空白规则：token 间空白与行首缩进都取自格式化片段（headless IC 2026.2.6 实测：平台 XML formatter 会把文本节点各行归一到标准子元素缩进，golden `xml-sql-island-preserved` 即该参考输出）。XML Layer 不自行发明 SQL 缩进规则，也不把多行 Island 压扁成一行；SQL 关键字大小写、逗号位置与 SQL 缩进的最终归属是 SQL Layer（#14）职责，本票不在 XML 层预设。
- 本票对 Island 的硬性保留承诺：Island 行数不丢、非空白 SQL token 文本逐字保留、占位符与字符串字面量逐字保留、CDATA / 实体 / 注释按受保护 span 保留。Island 内部行首空格的精确宽度由 XML 参考输出决定；SQL Layer 接管后以 SQL 样式为准。
- 受保护 span 清单沿用 ADR-0006：`#{...}` / `${...}` 整体、CDATA 整体、XML 注释整体、引号属性值、实体引用；这些内容逐字符比对，被改写即 `PROTECTED_SPAN_MISMATCH`。

### 4. Prolog 与根标签边界

- XML 声明、`<!DOCTYPE ...>`（含内部子集 `[ ... ]`）留在不透明前缀里，绝不进入临时文档或回填区域（spike #7 不变量 1）；重组后前缀与源文件逐字符相等。
- 根 `<mapper>` 开 / 闭标签按原样保留：本层不处理根开标签自身的属性换行（实践中根标签只有 namespace；根标签属性折行若成为需求，走宿主临时文档的同等路径，不在本票扩大范围）。

### 5. 幂等

XML Layer 输出再过一次 XML Layer 结果不变。该断言本票就在纯 JUnit golden 与平台宿主测试里固化，不留给后续幂等 ticket：golden 测试对 `format(format(input))` 与 `format(input)` 逐字符相等；平台测试用真实宿主复核同一不变量。

## 拒绝的替代

- **在真实整份 Mapper 上跑平台 `CodeStyleManager.reformat`**：spike #7 实测会重排 DTD 内部子集缩进，且绕过 spike #5 选中的“临时 `<root>` 不被 MBC / MybatisX 识别”的隔离；本插件不在真实整文件上跑平台 reformat。
- **XML Layer 自造缩进 / 属性换行 / 空行规则**：违反“零配置、跟随 IDEA 样式”的共存约定，也会与平台样式设置脱钩。
- **回填锚在字符偏移或行号**：格式化后偏移必然漂移；锚点仍是有序 token 序列（ADR-0006 §1）。
- **XML 层主动重排 SQL 行首缩进或改写 SQL 空白**：越界进入 SQL Layer 职责；XML formatter 对文本节点的保留行为由平台测试断言，不在这里补手写规则。
- **锚定失败时回填能对齐的部分**：构成部分写入，违反 spec Boundary Rules 与 ADR-0006 §5。

## 后果与未验证

已在本机 headless IC 2026.2.6、JDK 25 验证（`gw test` / `gw build`，结果见 `notes/13-xml-layer.md`）：

- 六个 XML golden 用例（resultMap + cache + cache-ref、标签间 0/1/2 空行、长属性列表、注释位置、嵌套 `<where>/<if>/<foreach>`、SQL Island 保留）经纯核心 + 脚本宿主与真实宿主两条路径对到签入的 `expected.xml`；期望输出来自真实平台 XML formatter 对输入的一次格式化，不是手写美观文本。
- 真实宿主输出与独立的整 Mapper 平台 reformat 参考逐字符一致；SQL Island 行数与非空白 token 文本逐字保留（行首缩进跟随 XML 参考输出，逐字节比对不适用，见 §3）；二次格式化幂等；非 Mapper 文档零调用、零改动；宿主失败 / 锚定失败 / 畸形文档都回到原文。

未验证（明确不写成已验证）：

- **detached 临时文档是否读取项目当前 `CodeStyleSettings`**：spike #5 §8 遗留；若 detached 文件退回全局默认样式，非默认 XML 设置（属性强制换行、空行上限）在临时文档上可能不生效。本票未做样式翻转对比；`XmlCodeStyle` 快照目前只携带缩进尺寸，后续随需要扩字段。
- **宿主命令 / 线程上下文**：`PlatformXmlFragmentHost` 把临时格式化包在 `WriteCommandAction` 内；FormatSession 计划阶段运行在后台 runner 线程（ADR-0008 §6），临时 PSI 变更在该上下文的撤销 / 锁行为未在 headless 复核；临时文件无 VirtualFile / Document，预期不产生真实文档撤销项，整文档替换的单撤销单位仍归 FormatSession。
- 长 OGNL 属性触发平台折行时，属性值受保护比对可能失败 → 安全降级原样；真实长度分布未测量（spike #7 风险残留 3）。
- IU + Database Tools 插件下 XML formatter 与实体 / CDATA 保留是否与 IC 一致；真实 IDE（装 MBC 3.7.3）识别绕过与撤销 / 重做；2000 行量级 XML 层性能：未在本票复核。
