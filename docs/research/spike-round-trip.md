# Spike：实体 / CDATA / DOCTYPE 往返安全（issue #7 指针）

issue #7 验收标准里提到的本文件；正式结论、证据用例、失败保护动作、风险与未验证项都在：

**[`docs/research/spike-entities-cdata-doctype.md`](./spike-entities-cdata-doctype.md)**

一句话结论（IC 2026.2.6 headless 实测，18 用例 0 失败）：

- 实体引用（含 `&lt;` `&gt;` `&amp;` `&quot;` `&apos;` `&#10;` `&#x41;`，SQL 文本与 OGNL 属性值两种位置）原样往返，未解码、未双重转义；平台侧改写实体即锚定失败、整段原样保留。
- CDATA 边界与正文逐字符保留（含 `<` `&`、换行、`]]` 边界、相邻占位符）；CDATA 内实体形状文本按字面保留。
- DOCTYPE / XML 声明 / 内部子集是不透明 prolog：不进临时 `<root>` 文档、不进回填区域，重组后字节不变；平台整文件 reformat 会重排内部子集缩进，本链路不采用该路径。
- 不变量交接给 #16 / #23 / #26：`/home/shuora/.cache/msf-agent/notes/07-entities.md`。
