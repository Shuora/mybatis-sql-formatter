# 共享 Mapper Envelope 解析点：根标签 / prolog 只扫描一次

Issue #35（parent #1，评审规范轴）：`<mapper>...</mapper>` 的纯文本切分此前在三处各自实现——`MapperXmlDetector`（识别闸门）、`xml/MapperDocument`（XML 锚定区间）、`selection/MapperTopLevelElements`（选区 body 区间）。根标签 / prolog 规则一改要同时改三处，检测闸门、XML 锚定与选区键可能静默漂移（Duplicated Code / Shotgun Surgery）。

## 背景与约束

- ADR-0004：核心 seam 是 IDE-free 纯函数，不碰 Project / PSI / VFS / XML 解析器；共享解析点必须保持这一约束，可在纯 JUnit 下测试。
- ADR-0005：根标签规则的权威表述是「跳过 XML 声明、注释、处理指令、DOCTYPE 声明与空白之后的第一个元素标签」；证据判据（mapper DOCTYPE / 非空 namespace）属于识别策略，不属于区间切分。
- 本票是**纯重构**：不改变任何可观察行为。现有 IC 全量用例、全部 golden `expected.xml` 与幂等门槛一律不重生成；新增对拍用例只锁定既有结论与区间一致性。

## 决策

### 1. 唯一解析点 `xml/MapperEnvelope`

`MapperEnvelope.parse(text: String): MapperEnvelope` 是根 / prolog 规则的唯一实现，输出两种结果：

- `Present`：`openStart / openEnd`（根开标签区间）、`rootName`（原样保留大小写）、`selfClosing`（`/>` 自闭合判定）、`attributes`（开标签属性体原文）、`bodyStart / bodyEnd`（body 区间）、`closeStart / closeEnd`（闭标签区间，缺失为 `null`）、`trailingStart`（尾部起点）；并提供 `prolog / openTag / body / closeTag / trailing` 切片助手与 `attribute(name)` 属性取值（引号剥离，不做实体解码与空白归一）。
- `Miss(reason)`：空白、无根标记、开标签无 `>`、开标签体内含第二个 `<` 四类失败；**不抛异常穿透到调用方**。

解析规则：跳过空白、`<?...?>`、`<!--...-->`、`<!DOCTYPE ...>` 之后定位第一个元素标签；根开标签体内出现第二个 `<` 视为不可锚定；闭标签按根名大小写不敏感匹配。

### 2. 调用点只保留各自策略，不再扫描根标签

| 调用点 | 保留的策略（历史行为） | 从 Envelope 派生的部分 |
| --- | --- | --- |
| `MapperXmlDetector` | 根名必须精确等于 `mapper`；mapper DOCTYPE / 非空 namespace 证据；异常收敛为 `false` | 根名、namespace 属性、prolog 跳过 |
| `MapperDocument` | 根名精确等于 `mapper`；闭标签大小写敏感复核；自闭合 / 缺闭标签不锚定 | prolog、开标签、body、闭标签、尾部切片 |
| `MapperTopLevelElements` | 根名大小写不敏感；自闭合 / 缺闭标签回退 whole-file；body 内元素扫描不变 | body 起点 / 终点区间 |

识别证据（DOCTYPE public id / DTD 名匹配）仍留在 `MapperXmlDetector`：它是 ADR-0005 的识别策略，不是区间切分规则。

### 3. 契约与不变量

- 对任意 `Present` 结果，`prolog + openTag + body + (closeTag ?: "") + trailing` 逐字节重组回原文。
- `bodyStart == openEnd`；`closeStart == null` 时 `bodyEnd == bodyStart`、`trailingStart == openEnd`。
- Envelope 不做实体解码、不做属性值归一、不启动 XML 解析器；切片对平台 fragment 格式化器是 opaque 的（ADR-0006 / ADR-0009）。
- 三处调用点在相同输入上的结论由 `xml/MapperEnvelopeCrossCheckTest` 对拍锁定：检测布尔、锚定切片、顶层元素键列表与 Envelope 区间一致。

### 4. 与旧扫描的对齐说明

旧 `MapperDocument` / `MapperTopLevelElements` 用正则在全文搜索第一个 `<mapper` 令牌，不跳过 prolog 标记；旧检测器跳过 prolog。共享解析点统一采用 ADR-0005 表述的 prolog 跳过规则：出现在真实根标签之前的 `<mapper` 文本令牌（注释、DOCTYPE 内部子集等畸形 / 非代表性输入）不再被当作锚点。现有 golden 与全部既有用例均不命中这一边缘；受支持输入上的输出与改动前逐字节一致。

## 拒绝的替代

- **三处各自保留根正则、只抽公共工具函数**：规则仍有三处入口，漂移风险没有消除。
- **引入 JAXP / PSI 解析器做根定位**：违反 ADR-0004 纯 seam，且把良构性闸门提前到识别 / 锚定层（ADR-0005 §3 的边界划分）。
- **把识别证据（DOCTYPE / namespace 判据）下沉进 Envelope**：区间切分变成识别策略的依赖，后续改证据规则会牵动锚定与选区；Envelope 只负责结构区间。

## 后果与未决

- 后续根标签 / prolog 规则调整只改 `MapperEnvelope` 一处；检测、锚定、选区三处的派生结论自动一致。
- 本票不改变检测真假、不改任何 golden、不改选区键算法；元素级扫描（`select` / `resultMap` / ... 顶层识别）保持原样。
- 本机未验证：真实仓库中历史 Mapper（命名空间前缀根标签、DOCTYPE 内部子集含 `>` 等）在共享解析点上的边界表现；属识别覆盖率问题，不在本票范围。

Status: accepted
