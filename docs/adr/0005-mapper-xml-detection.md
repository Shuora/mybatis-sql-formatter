# Mapper XML 识别：纯文本根标签 + MyBatis 特征，非 Mapper 一律 no-op

Issue #9（parent #1）：ReformatCode 入口只应接管 MyBatis Mapper XML；普通 XML、配置 XML、malformed XML 与非 XML 文件必须保持原样。识别规则在 issue #3 固定的纯函数 seam（ADR-0004）内落地，核心识别器不碰 Project / PSI / VFS。

## 背景与约束

- spec #1「Coexistence Contract / Scope and Selection」：非 Mapper XML 不做任何事，交回 IDEA 原有行为；插件对普通 XML 零副作用（User Stories 24-25）。
- ADR-0004：`MapperXmlFormatter.format` 是 IDE-free 纯函数，内部不得出现 Project、PSI、`CodeStyleSettings` 或平台服务；识别逻辑必须能在纯 JUnit 下测试。
- issue #9 验收标准：带 namespace 的 `<mapper>` true；带 MyBatis DOCTYPE 但缺 namespace 的 `<mapper>` true；`<project>`、`<html>`、无 namespace 的 `<mapper>` false；malformed XML false 且不抛异常。
- spike #4 结论：入口是 `AnActionListener`（动作派发层），入口自己过滤 Mapper XML；动作层拿到的是 `VirtualFile` / 编辑器上下文，PSI 根标签要在边界层取得。

## 决策

### 1. 识别器是纯文本函数

`io.github.shuora.mybatissqlformatter.MapperXmlDetector.isMapperXml(text: String): Boolean`：输入原始文件文本，输出布尔；内部只用字符串扫描与正则，不启动 XML 解析器，不引用平台类。判定内容权威：文件名 / 扩展名只是入口适配器在读取文本前的快筛提示，**不传入识别器**——文件名既不能把内容为负的结果升级为 true，也不能把内容为正的结果降级为 false。早期版本曾在识别器签名上保留一个未使用的 `fileName` 形参，issue #39（交付前评审收口）将其删除；扩展名快筛仍在入口适配器一侧。

### 2. 判定规则（强 / 弱分层）

结果为 true **当且仅当**同时满足：

1. **根标签是 `<mapper>`**：跳过 XML 声明、注释、处理指令、DOCTYPE 声明与空白之后的第一个元素标签名为 `mapper`。
2. **至少一条强 MyBatis 证据**成立：
   - **强判据 A — Mapper DOCTYPE**：DOCTYPE 声明中的公共标识 `-//mybatis.org//DTD Mapper 3.0//EN`，或 DTD 名 `mybatis-3-mapper.dtd`（大小写不敏感）。`mybatis-3-config.dtd`（mybatis-config.xml）与 `mybatis-generator-config_1_0.dtd`（MBG 配置）不算。
   - **强判据 B — 根命名空间**：根 `<mapper>` 携带非空白的 `namespace` 属性（单 / 双引号、无引号均可；空串与纯空白不算）。

**弱判据与拒绝层**（命中即 false）：

- 根是 `<mapper>` 但既无 namespace 也无 mapper DOCTYPE：伪 Mapper，false。
- `namespace` 出现在非根元素上、或 mapper DOCTYPE 配的根标签不是 `<mapper>`：证据不属于根，false。
- 空白文件、非 XML 文本、文档头部 malformed（根开标签没有合法 `>`、根之前出现闭合标签等）：false。
- 文件名扩展名单独存在时不产生 true；内容判定优先于文件名。

### 3. 容错保证

识别过程中任何异常都收敛为 false，不向入口抛出；空文件、纯空白、SQL 文本、未闭合标签都不抛异常。文档根部之后的深层良构性不属于识别层：根标签与特征已识别为 Mapper、但内部语句解析失败的情形，留给格式化层失败路径处理（ADR-0003：解析失败保持原样并每文件提示一次）。

### 4. `format` 的 no-op 保证

`MapperXmlFormatter.format` 首先经过识别器；判定为 false 时**原样返回输入文本**：不重排空白、不改行尾、不做编码或实体归一化、不抛异常。判定为 true 时，本票仍是透传（真实 XML / SQL 排版由后续格式化 ticket 落地）。

## 拒绝的替代

- **PSI 根标签识别**（在识别器里读 `XmlFile.rootTag` / `namespace`）：违反 ADR-0004 纯 seam，迫使纯 JUnit 测试依赖平台生命周期；PSI 适配留在入口适配器（拿到 `PsiFile` 文本后再调用纯识别器）。
- **JAXP / 平台 XML 解析器做良构性闸门**：解析器对 malformed 抛 `SAXParseException`，且引入实体 / DOCTYPE 外部加载等副作用；识别层用容忍式扫描给出 false 即可，良构性是格式化层的责任。
- **按文件名 / 扩展名判定**：扩展名是弱提示，不能单独把文件判成 Mapper；内容证据才是强判据。
- **任意位置出现 `namespace` 即识别为 Mapper**：会把 mybatis-config、Spring 配置等含同名属性的 XML 误判为 Mapper。

## 后果与未决

- 后续 #10（ReformatCode 入口）、#13（选区 / 元素扩展）、#16（失败与提示）直接调用 `MapperXmlDetector`；入口适配器负责 `PsiFile` / `VirtualFile` → 文本的解析，并可先用扩展名 / 文件类型快速跳过。
- 根标签 / prolog 的区间切分自 issue #35 起由共享解析点 `MapperEnvelope` 唯一承担（见 ADR-0021）；本 ADR 只约束识别证据规则，不再描述区间扫描实现。
- 纯 JUnit 覆盖识别正反例与 no-op；平台 `BasePlatformTestCase` 集成宿主里的非 Mapper no-op 断言随入口 ticket 落地（ADR-0004 Seam 2）。
- 本机未验证：真实仓库中历史 Mapper（MyBatis 2 风格、DOCTYPE 缺失且 namespace 写法变体）的识别覆盖率；带命名空间前缀的根标签；`PsiFile` 适配器重载本身——本票不实现 PSI 重载，保持核心 IDE-free。

Status: accepted
