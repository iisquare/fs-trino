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

官方文件中有 7 个带 `PATCH(fs-trino)` 标记：

- `MongoTableHandle.java`：保存 TopN 排序键和单表聚合状态；投影、过滤和 Limit 更新保留这些状态。
- `MongoMetadata.java`：实现 `applyTopN` 和安全的单表聚合下推，校验类型、方向、聚合函数和分组方式。
- `MongoSession.java`：执行 TopN 和聚合管道；同时让 Mongo 元数据兼容官方 `ObjectId` 名称。
- `MongoSessionProperties.java`：增加默认开启的 `topn_pushdown_enabled`、`aggregation_pushdown_enabled` 会话属性。
- `MongoColumnHandle.java`：元数据序列化时保持 `ObjectId` 兼容名称。
- `ObjectIdType.java`：SQL 类型改为 `FsObjectId`，提供新旧元数据名称映射。
- `ObjectIdFunctions.java`：函数改为 `fs_*` 名称并绑定 `FsObjectId`。

新增的本地文件：

- `FsMongoPlugin.java`：注册 `fs_mongodb`、`FsObjectId` 和本地函数。
- `MongoAggregation.java`、`MongoAggregateColumn.java`、`MongoGroupKey.java`：构造全局和分组聚合管道。
- `MongoSortItem.java`：可序列化的排序键及方向。
- `MongoTopN.java`：TopN 合法性判断、查询构造和管道构造。

其余 30 个官方文件保持逐字节一致。`docs/vendored-mongodb.sha256` 记录未修改文件的实际校验值，以及 7 个已修改文件对应的上游校验值。

`fs_mongodb` 使用独立 classloader，MongoDB Java 驱动、OpenTelemetry instrumentation、Trino cache 和 Joda-Time 等运行期依赖随 `fs-trino` 部署包分发。

## 排序语义

Trino 483 的连接器 SPI 只有 `applyTopN`，没有独立的 `applySort`。因此只下推 `ORDER BY ... LIMIT`；没有 `LIMIT` 的全局 `ORDER BY` 仍由 Trino 保证。

- 当所有排序键都是 `ASC NULLS FIRST` 或 `DESC NULLS LAST` 时，空值位置与 MongoDB 原生顺序一致，使用 `find().sort().limit()`，可继续利用合适的索引。
- 只要有一个排序键使用其他空值位置，就为全部排序键计算 `null/missing` 标记，再执行 `$sort`、`$limit`。
- 聚合管道启用 `allowDiskUse`，避免大数据集触发 MongoDB 默认 100 MB 内存排序限制。
- 计算字段名会避开投影列和所有排序字段，防止覆盖真实数据。

只有 BSON 比较和 Trino 比较在所有支持值上一致的标量类型才下推：

- `BOOLEAN`
- `TINYINT`、`SMALLINT`、`INTEGER`、`BIGINT`
- `VARCHAR`
- `DECIMAL`
- `DATE`、`TIMESTAMP`、`TIMESTAMP WITH TIME ZONE`
- `FsObjectId`

`REAL`、`DOUBLE`、`TIME`、`CHAR`、JSON、数组、ROW、表达式以及同一字段方向冲突都会回退到 Trino。`LIMIT 0` 和超过 `Integer.MAX_VALUE` 的值也不下推。

MongoDB 连接器始终只生成一个 split，因此游标或聚合管道输出的顺序就是全局顺序；只有通过上述校验时才设置 `topNGuaranteed=true`。

## 单表查询下推

除官方已有的谓词、投影、Limit 和动态过滤外，本地补丁补齐以下单表能力：

- `COUNT(*)`、`COUNT(column)`，支持无分组和单个 `GROUP BY` 分组集。
- `MIN(column)`、`MAX(column)`，输出类型与输入类型相同。
- 同一查询内的多个受支持聚合会在一次 MongoDB 聚合中一起计算。
- 无聚合函数的 `SELECT DISTINCT` 通过同一分组管道下推。
- 静态过滤在聚合前执行；分组键中的 `null` 和缺失字段都归一化为 SQL NULL。

分组键支持 `BOOLEAN`、整数、`VARCHAR`、`DECIMAL`、`FsObjectId`、`TIMESTAMP_MILLIS`、`TIMESTAMP_TZ_MILLIS`。`MIN/MAX` 使用与 TopN 相同的 BSON 顺序白名单；`COUNT(column)` 只判断 null/missing，因此可覆盖现有谓词支持的标量类型。

全局聚合使用 `$facet` 保证空输入仍产生一行：`COUNT` 返回 0，`MIN/MAX` 返回 NULL。分组聚合在空输入时不产生行，符合 SQL 语义。聚合管道同样开启 `allowDiskUse`。

以下场景明确回退到 Trino：

- `SUM`、`AVG`：Trino 会进行整数提升、Decimal 精度和溢出检查，与 MongoDB 数值累加不完全等价。
- `COUNT(DISTINCT ...)`、带 `FILTER` 的聚合、有序聚合。
- `ROLLUP`、`CUBE`、`GROUPING SETS` 等多个分组集。
- `REAL`、`DOUBLE`、`DATE`、`TIME`、`CHAR`、数组、ROW、JSON 等不能证明分组语义一致的类型。

前缀 `LIKE 'literal%'` 不再额外生成 Mongo 正则：实测 Trino 483 会先把可下推的模式归一化为字符串范围 `TupleDomain`，官方过滤代码已经生成 `$gte/$lt`。复杂通配符和 `%contains%` 保留在 Trino，避免引入不必要的正则扫描和语义偏差。

## 升级 Trino

1. 从目标 Trino tag 取 `plugin/trino-mongodb/src/main/java` 下的全部官方文件替换基线。
2. 对照本文件的 7 个补丁文件和新增类，适配 SPI、类型系统或 MongoDB Java 驱动的变化。
3. 更新 `build.gradle` 中的 Trino、MongoDB Java 驱动、OpenTelemetry instrumentation 和 Joda-Time 版本。
4. 重新生成 `docs/vendored-mongodb.sha256`。
5. 执行 `gradle test`、`gradle build`，并用真实 Trino 同时加载官方 `mongodb` 与 `fs_mongodb`，验证两种 ObjectId 类型、元数据互读、TopN 和聚合下推。

## 验证

```bash
sha256sum -c docs/vendored-mongodb.sha256
gradle test
gradle build
```

单元测试：

- `MongoTopNTest`：类型白名单、空值位置、多键顺序、计算字段冲突、TopN 收紧和回退条件。
- `MongoAggregationTest`：全局空输入默认值、分组键 NULL 归一化、Count/Min/Max 管道结构。
- `FsObjectIdTypeTest`：唯一 SQL 类型名、函数隔离所依赖的 descriptor，以及官方兼容的元数据名称。
