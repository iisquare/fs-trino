# fs_mongodb 与上游同步说明

`fs_mongodb` 以 Trino 483 官方 `plugin/trino-mongodb` 为基线，保留 Apache License 2.0 文件头，并作为 `fs-trino` 插件目录中的独立连接器运行。官方镜像的 `mongodb` 主 jar 和 services jar 均不替换，两个连接器可以同时加载。

## 类型与函数隔离

官方 `mongodb` 注册自定义 SQL 类型 `ObjectId`。并行连接器的类来自另一个插件 classloader，即使类名和 descriptor 都相同，Trino 483 的 `TypeRegistry` 也会把它们视为不同类型并拒绝重复注册。因此本地连接器使用：

- SQL 类型：`FsObjectId`
- 构造函数：`fs_objectid()`、`fs_objectid(varchar)`
- ObjectId 时间转换：`fs_objectid_timestamp(FsObjectId)`、`fs_timestamp_objectid(timestamp with time zone)`
- 连接器名：`fs_mongodb`

这些名称与官方 `ObjectId`、`objectid`、`objectid_timestamp`、`timestamp_objectid` 完全分开。MongoDB 中仍存储 BSON ObjectId，不需要迁移数据。

Mongo `_schema` 元数据历史格式保存的是 `ObjectId`。为了便于两个连接器读取同一批表：

- `fs_mongodb` 写元数据时仍把 `FsObjectId` 序列化为 `ObjectId`。
- 加载元数据时，`ObjectId`（以及已经写入的 `FsObjectId`）都会映射为本地 `FsObjectId` 类型。
- 官方连接器读取这些元数据时仍看到 `ObjectId`，可以继续正常查询。

跨 catalog 比较 `FsObjectId` 和官方 `ObjectId` 时，需要分别转为 `VARCHAR` 后比较。

## 本地补丁清单

官方文件中有 10 个带 `PATCH(fs-trino)` 标记：

- `MongoTableHandle.java`：保存 TopN 排序键、单表聚合状态和 `LIKE` 正则谓词；投影、过滤、Limit 和 TopN 更新保留这些状态。
- `MongoMetadata.java`：实现 `applyTopN`、安全的单表聚合下推和 `LIKE` 表达式下推，校验类型、方向、聚合函数、分组方式及模式格式。
- `MongoSession.java`：把 `LIKE` 正则与 `TupleDomain` 条件合并后用于查询和删除，同时执行 TopN 和聚合管道，并让 Mongo 元数据兼容官方 `ObjectId` 名称。
- `MongoPageSource.java`：标量读取只接受可无损映射为声明类型、且落在 Trino 值域内的 BSON 值；其他值统一解码为 NULL，与下推表达式保持一致。
- `MongoPageSourceProvider.java`：动态过滤跳过已经下推 Limit、TopN 或聚合的句柄，防止把结果后过滤改为扫描前过滤。
- `MongoSessionProperties.java`：增加默认开启的 `topn_pushdown_enabled`、`aggregation_pushdown_enabled` 会话属性。
- `MongoClientConfig.java`：增加 `mongodb.topn-native-sort-enabled`，配置默认是否信任声明类型并使用索引友好的原生 TopN 排序。
- `MongoColumnHandle.java`：元数据序列化时保持 `ObjectId` 兼容名称。
- `ObjectIdType.java`：SQL 类型改为 `FsObjectId`，提供新旧元数据名称映射。
- `ObjectIdFunctions.java`：函数改为 `fs_*` 名称并绑定 `FsObjectId`。

新增的本地文件：

- `FsMongoPlugin.java`：注册 `fs_mongodb`、`FsObjectId` 和本地函数。
- `MongoAggregation.java`、`MongoAggregateColumn.java`、`MongoGroupKey.java`：构造全局和分组聚合管道。
- `MongoSortItem.java`：可序列化的排序键及方向。
- `MongoTopN.java`：TopN 合法性判断、查询构造和管道构造。
- `MongoLikePredicate.java`：可序列化的字段正则谓词，以及只匹配标量 BSON 字符串的查询构造。
- `MongoLikePushdown.java`：把 Trino `LIKE` 调用转换为保留 SQL 通配符、转义和锚定语义的 MongoDB 正则。
- `MongoValueNormalizer.java`：统一定义可无损转换的标量范围、读取兼容检查及 MongoDB 规范化表达式。

其余 27 个官方文件保持逐字节一致。`docs/vendored-mongodb.sha256` 记录未修改文件的实际校验值，以及 10 个已修改文件对应的上游校验值。

`fs_mongodb` 使用独立 classloader，MongoDB Java 驱动、OpenTelemetry instrumentation、Trino cache 和 Joda-Time 等运行期依赖随 `fs-trino` 部署包分发。

## 排序语义

Trino 483 的连接器 SPI 只有 `applyTopN`，没有独立的 `applySort`。因此只下推 `ORDER BY ... LIMIT`；没有 `LIMIT` 的全局 `ORDER BY` 仍由 Trino 保证。

- 默认启用索引友好的原生排序。空值位置全部与 MongoDB 原生顺序一致时直接 `find().sort().limit()`；需要不同空值位置但后续排序键仍符合原生顺序时，把首键拆成非 NULL/NULL 两个互斥分支并分别原生排序取 N，再按 SQL 顺序拼接。常规 `ASC NULLS LAST` 和 `DESC NULLS FIRST` 因此仍可利用首键索引。
- `topn_native_sort_enabled` 默认开启，表示信任 `_schema` 声明类型与实际 BSON 类型一致。集合混用 BSON 类型时关闭该属性，连接器改用严格规范化管道：先验证并计算排序值，再计算 SQL NULL 标记并执行 `$sort`、`$limit`。严格模式不能利用字段索引，但覆盖类型转换和任意多键空值顺序。
- 原生 `find` 与聚合管道都启用 `allowDiskUse`，避免大数据集触发 MongoDB 默认 100 MB 内存排序限制。
- 计算字段名会避开投影列和所有排序字段，防止覆盖真实数据。

只有 BSON 比较和 Trino 比较在所有支持值上一致的标量类型才下推：

- `BOOLEAN`
- `TINYINT`、`SMALLINT`、`INTEGER`、`BIGINT`
- `VARCHAR`
- `DECIMAL`
- `DATE`、`TIMESTAMP`、`TIMESTAMP WITH TIME ZONE`
- `FsObjectId`

`REAL`、`DOUBLE`、`TIME`、`CHAR`、JSON、数组、ROW、表达式以及同一字段方向冲突都会回退到 Trino。`LIMIT 0` 和超过 `Integer.MAX_VALUE` 的值也不下推。

“支持类型”只表示存在确定的规范化规则，不表示 MongoDB 已经保证物理类型。严格模式下，整数只接受无小数部分且在目标宽度内的 BSON 数值；`DECIMAL` 必须精确落入声明精度/小数位；`VARCHAR` 只接受 BSON 字符串；`DATE` 和时间戳还必须位于 Trino 可安全表示的范围。其余值在普通读取和规范化管道中成为 NULL。使用原生快路径前必须确认实际 BSON 类型与声明类型一致。

MongoDB 连接器始终只生成一个 split，因此游标或聚合管道输出的顺序就是全局顺序；只有通过上述校验时才设置 `topNGuaranteed=true`。

## 单表查询下推

除官方已有的谓词、投影、Limit 和动态过滤外，本地补丁补齐以下单表能力：

- `COUNT(*)`、`COUNT(column)`，支持无分组和单个 `GROUP BY` 分组集。
- `MIN(column)`、`MAX(column)`，输出类型与输入类型相同。
- 同一查询内的多个受支持聚合会在一次 MongoDB 聚合中一起计算。
- 无聚合函数的 `SELECT DISTINCT` 通过同一分组管道下推。
- 静态过滤在聚合前执行；分组键先经过类型规范化，无效值、`null` 和缺失字段都归一化为 SQL NULL。

分组键支持 `BOOLEAN`、整数、`VARCHAR`、`DECIMAL`、`FsObjectId`、`TIMESTAMP_MILLIS`、`TIMESTAMP_TZ_MILLIS`。`MIN/MAX` 使用与 TopN 相同的规范化值；`COUNT(column)` 也统计规范化后非 NULL 的值，因此类型不匹配不会被误计。`COUNT(*)` 仍直接统计文档行数。

Limit、TopN 或聚合一旦完成下推，其表句柄不再接收新的谓词下推，动态过滤也跳过这类句柄。这样可以保证外层过滤、HAVING 和连接生成的动态条件由 Trino 在下推结果之上执行，不会被合并到 `$group` 或 `$sort/$limit` 之前。

全局聚合使用 `$facet` 保证空输入仍产生一行：`COUNT` 返回 0，`MIN/MAX` 返回 NULL。分组聚合在空输入时不产生行，符合 SQL 语义。聚合管道同样开启 `allowDiskUse`。

以下场景明确回退到 Trino：

- `SUM`、`AVG`：Trino 会进行整数提升、Decimal 精度和溢出检查，与 MongoDB 数值累加不完全等价。
- `COUNT(DISTINCT ...)`、带 `FILTER` 的聚合、有序聚合。
- `ROLLUP`、`CUBE`、`GROUPING SETS` 等多个分组集。
- `REAL`、`DOUBLE`、`DATE`、`TIME`、`CHAR`、数组、ROW、JSON 等不能证明分组语义一致的类型。

普通过滤继续通过 `TupleDomain` 下推：`=`/`IN`/范围/`BETWEEN`/`<>`/`NOT IN`/空值判断分别生成 `$eq`、`$in`、范围、补集范围和空值判断；多列条件在 MongoDB 中按合取执行。每个列条件同时复用 `MongoValueNormalizer.normalizedValue` 校验 BSON 类型、数值范围、精度和日期边界，使错误类型、缺失字段及越界值与读取器一样解码为 SQL `NULL`。值域不允许 `NULL` 时这些物理值被排除；值域允许 `NULL` 时它们进入匹配，因此 `column IN (...) OR column IS NULL`、`IS NULL` 和 `IS NOT NULL` 在弱类型集合上也与 Trino 一致。原始字段比较仍作为独立条件保留，便于索引规划。跨列 `OR`、`NOT LIKE`、动态模式和其他无法用 `TupleDomain` 等价表示的表达式继续由 Trino 执行。

`VARCHAR` 列上的 `LIKE` 由表达式下推补充处理。转换器用 `%`/`_` 生成包含换行的任意字符匹配，对正则元字符和显式 `ESCAPE` 做字面量转义，并用绝对首尾锚定。生成的条件同时包含普通 `$regex`（便于索引规划）和 `$expr` 类型检查，只有字段本身是 BSON 字符串时才匹配；因此不会把数组中的字符串元素误当成 `VARCHAR` 标量。非 `VARCHAR`、DBRef、数组位置列、动态模式以及无效转义序列继续由 Trino 判断；Trino 483 的匹配器按 UTF-16 code unit 处理非 BMP 字面量并拒绝非 BMP `ESCAPE`，因此这两类模式也保留在 Trino。前缀模式可能同时带有 Trino 归一化出的字符串范围和正则条件，两者语义一致。

删除与读取共用完整过滤器，并为 `deleteMany` 显式指定简单二进制 collation，避免集合默认的大小写不敏感规则影响 `LIKE` 或普通比较。`TupleDomain.none()` 生成恒假 `$expr`，`DELETE ... WHERE FALSE` 不会退化为空过滤器。

## 升级 Trino

1. 从目标 Trino tag 取 `plugin/trino-mongodb/src/main/java` 下的全部官方文件替换基线。
2. 对照本文件的 10 个补丁文件和新增类，适配 SPI、类型系统或 MongoDB Java 驱动的变化。
3. 更新 `build.gradle` 中的 Trino、MongoDB Java 驱动、OpenTelemetry instrumentation 和 Joda-Time 版本。
4. 重新生成 `docs/vendored-mongodb.sha256`。
5. 执行 `gradle test`、`gradle build`，并用真实 Trino 同时加载官方 `mongodb` 与 `fs_mongodb`，验证两种 ObjectId 类型、元数据互读、常规谓词/`LIKE`、TopN 和聚合下推。

## 验证

```bash
sha256sum -c docs/vendored-mongodb.sha256
gradle test
gradle build
```

单元测试：

- `MongoTopNTest`：类型白名单、原生排序资格、NULL 分区管道、规范化排序值、空值位置、多键顺序、计算字段冲突、TopN 收紧和回退条件。
- `MongoAggregationTest`：全局空输入默认值、分组键/计数/极值规范化、Count/Min/Max 管道结构。
- `MongoValueNormalizerTest`：精确整数、Decimal 精度、日期与时间戳边界、错误物理类型的 NULL 语义。
- `MongoTableHandleTest`：Limit、TopN、聚合之后的过滤屏障。
- `MongoLikePushdownTest`：通配符、换行、Unicode、正则元字符、显式转义、无效模式及下推列限制。
- `MongoFilterPushdownTest`：`=`、`IN`、`NOT IN`、范围、`BETWEEN`、空值判断、nullable 弱类型校验、恒假空域、多列组合及 `LIKE` 与普通条件合并。
- `FsObjectIdTypeTest`：唯一 SQL 类型名、函数隔离所依赖的 descriptor，以及官方兼容的元数据名称。
