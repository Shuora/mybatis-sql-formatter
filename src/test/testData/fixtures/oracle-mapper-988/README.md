# oracle-mapper-988 — de-sensitized issue #53 / spec #49 performance fixture

Stable path contract for the issue #54 closing regression: do not move or rename this directory or
`input.xml`; the regression suite resolves it through `TestDataPaths.resolve("fixtures/oracle-mapper-988/input.xml")`.

## Origin and reconstruction

The original 988-line Oracle Mapper is **not present in this environment**. This fixture was rebuilt
from the structural description in spec #49 (`issue-49.md`, "Further Notes"):

| Spec fact | Fixture counterpart |
| --- | --- |
| File ~988 lines | `input.xml` is exactly 988 lines (LF, trailing newline) |
| `selectOrdQueryDao` selected block at lines 24–260 (237 lines) | Open tag line 24, close tag line 260, same `id` |
| Main select-list / where island (spec: 1139 anchored tokens) | Lines 25–71, long select list + `WHERE` pad conditions |
| `inner join (` subquery island (spec: 639 tokens, lines 72–104) | Lines 72–104, `inner join (` + Oracle `ROWNUM` / `NVL` / `CONNECT BY` subquery |
| `CASE` branch island with the unique `&lt;&gt;` | Lines 106–123: `MAX(CASE WHEN NVL(h.OPER_REF_ID, 0) &lt;&gt; 0 ...)` |
| Tiny aggregate island (spec: 8 tokens) | Lines 125–128: `GROUP BY` / `HAVING` / aggregate tail |
| Second entity-bearing island | First `<update>` suffix statement carries one more `&lt;&gt;` |
| Dense SQL islands, dynamic `<if>` / `<where>` / `<foreach>` / `<trim>` | 141 statement elements; nested dynamic islands inside the main select and across suffix statements |
| Oracle-shaped SQL | `NVL`, `ROWNUM`, `CONNECT BY PRIOR`, hint comment, Oracle-style identifiers |

## De-sensitization

All company package names, table names, column names and business identifiers were replaced with
generic placeholders (`t_suffix_s_0`, `COL_A_0`, `#{refId_0}`, ...). No real schema, person name,
order number or internal identifier appears. The fixture is engine-independent at rest: it is plain
XML and placeholder text; the headless test does not require the Database Tools / SQL plugin.

## What the fixture does not reproduce

- The original anchored-token counts (1139 / 639 / 329 / 8) are engine- and formatter-dependent and
  cannot be reconstructed without the real sample. The fixture reproduces **structure, nesting depth,
  island count and text density**, not the original token inventory.
- Dialect-specific backfill behavior (spec #49 entity token-split matrix) belongs to tickets #52 / #54;
  this fixture only keeps the `&lt;&gt;` literals visible for preservation assertions.

## Layout

- Lines 1–3: XML declaration, DOCTYPE, root `<mapper>`.
- Lines 4–23: `resultMap`, `<cache>`, shared `<sql>`, comment, second `resultMap`, `<include>`.
- Lines 24–260: `selectOrdQueryDao` (the 237-line selected block from the spec problem statement).
- Lines 261–987: suffix `select` / `insert` / `update` / `delete` / `<sql>` statements, one CDATA
  select every eleven statements, blank line between statements.
- Line 988: `</mapper>`.