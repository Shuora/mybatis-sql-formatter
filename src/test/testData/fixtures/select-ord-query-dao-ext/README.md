# select-ord-query-dao-ext — spec #64 / ticket #68 whole-statement fixture

`input.xml` is the pre-format Mapper XML for the real `selectOrdQueryDaoExt` statement from the
issue #55 / spec #64 report (original statement body preserved byte-for-byte; only the mapper
wrapper header is copied from the same file so the fixture is a complete mapper document).

The regression does not check in a hand-written expected XML: the platform test runs the XML Layer
alone, takes the same statement SQL, formats it through the platform SQL formatter and welds the
tags back at runtime, then asserts the production chain output matches byte-for-byte and that a
second pass is stable.