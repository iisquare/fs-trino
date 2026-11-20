/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.trino.plugin.dameng;

import com.google.inject.Inject;
import io.trino.plugin.base.mapping.IdentifierMapping;
import io.trino.plugin.jdbc.BaseJdbcClient;
import io.trino.plugin.jdbc.BaseJdbcConfig;
import io.trino.plugin.jdbc.ColumnMapping;
import io.trino.plugin.jdbc.ConnectionFactory;
import io.trino.plugin.jdbc.JdbcTypeHandle;
import io.trino.plugin.jdbc.QueryBuilder;
import io.trino.plugin.jdbc.WriteMapping;
import io.trino.plugin.jdbc.logging.RemoteQueryModifier;
import io.trino.spi.TrinoException;
import io.trino.spi.connector.ConnectorSession;
import io.trino.spi.type.CharType;
import io.trino.spi.type.DecimalType;
import io.trino.spi.type.TimeType;
import io.trino.spi.type.TimestampType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;

import java.sql.Connection;
import java.sql.Types;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import static io.trino.plugin.jdbc.PredicatePushdownController.DISABLE_PUSHDOWN;
import static io.trino.plugin.jdbc.StandardColumnMappings.bigintColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.bigintWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.booleanColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.booleanWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.charReadFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.charWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.dateColumnMappingUsingSqlDate;
import static io.trino.plugin.jdbc.StandardColumnMappings.dateWriteFunctionUsingSqlDate;
import static io.trino.plugin.jdbc.StandardColumnMappings.decimalColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.doubleColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.doubleWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.integerColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.integerWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.longDecimalWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.realColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.realWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.smallintColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.smallintWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.shortDecimalWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.timeColumnMappingUsingSqlTime;
import static io.trino.plugin.jdbc.StandardColumnMappings.timeWriteFunctionUsingSqlTime;
import static io.trino.plugin.jdbc.StandardColumnMappings.timestampColumnMappingUsingSqlTimestampWithRounding;
import static io.trino.plugin.jdbc.StandardColumnMappings.timestampWriteFunctionUsingSqlTimestamp;
import static io.trino.plugin.jdbc.StandardColumnMappings.tinyintColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.tinyintWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.varbinaryColumnMapping;
import static io.trino.plugin.jdbc.StandardColumnMappings.varbinaryWriteFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.varcharReadFunction;
import static io.trino.plugin.jdbc.StandardColumnMappings.varcharWriteFunction;
import static io.trino.spi.type.Decimals.MAX_PRECISION;
import static io.trino.spi.StandardErrorCode.NOT_SUPPORTED;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.CharType.createCharType;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DecimalType.createDecimalType;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimeType.createTimeType;
import static io.trino.spi.type.TimestampType.createTimestampType;
import static io.trino.spi.type.TinyintType.TINYINT;
import static io.trino.spi.type.VarbinaryType.VARBINARY;
import static io.trino.spi.type.VarcharType.createUnboundedVarcharType;
import static io.trino.spi.type.VarcharType.createVarcharType;

public final class DamengClient
        extends BaseJdbcClient
{
    private static final Set<String> SYSTEM_SCHEMAS = Set.of(
            "SYS",
            "SYSAUDITOR",
            "SYSSSO",
            "CTISYS",
            "SYSJOB");

    @Inject
    public DamengClient(
            BaseJdbcConfig config,
            ConnectionFactory connectionFactory,
            QueryBuilder queryBuilder,
            IdentifierMapping identifierMapping,
            RemoteQueryModifier remoteQueryModifier)
    {
        super(
                "\"",
                connectionFactory,
                queryBuilder,
                config.getJdbcTypesMappedToVarchar(),
                identifierMapping,
                remoteQueryModifier,
                false);
    }

    @Override
    public Optional<ColumnMapping> toColumnMapping(
            ConnectorSession session,
            Connection connection,
            JdbcTypeHandle typeHandle)
    {
        Optional<ColumnMapping> forcedMapping = getForcedMappingToVarchar(typeHandle);
        if (forcedMapping.isPresent()) {
            return forcedMapping;
        }

        return switch (typeHandle.jdbcType()) {
            case Types.BOOLEAN -> Optional.of(booleanColumnMapping());
            case Types.BIT -> typeHandle.columnSize().orElse(1) <= 1
                    ? Optional.of(booleanColumnMapping())
                    : Optional.of(unboundedVarcharMapping());
            case Types.TINYINT -> Optional.of(tinyintColumnMapping());
            case Types.SMALLINT -> Optional.of(smallintColumnMapping());
            case Types.INTEGER -> Optional.of(integerColumnMapping());
            case Types.BIGINT -> Optional.of(bigintColumnMapping());
            case Types.REAL -> Optional.of(realColumnMapping());
            case Types.FLOAT, Types.DOUBLE -> Optional.of(doubleColumnMapping());
            case Types.NUMERIC, Types.DECIMAL -> Optional.of(decimalColumnMapping(decimalType(typeHandle)));
            case Types.CHAR, Types.NCHAR -> Optional.of(charColumnMapping(typeHandle.requiredColumnSize()));
            case Types.VARCHAR, Types.NVARCHAR, Types.LONGVARCHAR, Types.LONGNVARCHAR -> Optional.of(varcharColumnMapping(typeHandle.requiredColumnSize()));
            case Types.CLOB, Types.NCLOB, Types.SQLXML, Types.OTHER -> Optional.of(unboundedVarcharMapping());
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> Optional.of(varbinaryColumnMapping());
            case Types.DATE -> Optional.of(dateColumnMappingUsingSqlDate());
            case Types.TIME -> Optional.of(timeColumnMappingUsingSqlTime());
            case Types.TIMESTAMP -> {
                int precision = Math.max(0, Math.min(typeHandle.decimalDigits().orElse(0), TimestampType.MAX_SHORT_PRECISION));
                yield Optional.of(timestampColumnMappingUsingSqlTimestampWithRounding(createTimestampType(precision)));
            }
            // DAMENG has several vendor-specific types (INTERVAL, ROWID, JSON, etc.).
            // Expose them as VARCHAR instead of silently dropping otherwise queryable columns.
            default -> Optional.of(unboundedVarcharMapping());
        };
    }

    @Override
    public WriteMapping toWriteMapping(ConnectorSession session, Type type)
    {
        if (type == BOOLEAN) {
            return WriteMapping.booleanMapping("BIT", booleanWriteFunction());
        }
        if (type == TINYINT) {
            return WriteMapping.longMapping("TINYINT", tinyintWriteFunction());
        }
        if (type == SMALLINT) {
            return WriteMapping.longMapping("SMALLINT", smallintWriteFunction());
        }
        if (type == INTEGER) {
            return WriteMapping.longMapping("INTEGER", integerWriteFunction());
        }
        if (type == BIGINT) {
            return WriteMapping.longMapping("BIGINT", bigintWriteFunction());
        }
        if (type == REAL) {
            return WriteMapping.longMapping("REAL", realWriteFunction());
        }
        if (type == DOUBLE) {
            return WriteMapping.doubleMapping("DOUBLE", doubleWriteFunction());
        }
        if (type == DATE) {
            return WriteMapping.longMapping("DATE", dateWriteFunctionUsingSqlDate());
        }
        if (type instanceof DecimalType decimalType) {
            String dataType = "DECIMAL(" + decimalType.getPrecision() + ", " + decimalType.getScale() + ")";
            if (decimalType.isShort()) {
                return WriteMapping.longMapping(dataType, shortDecimalWriteFunction(decimalType));
            }
            return WriteMapping.objectMapping(dataType, longDecimalWriteFunction(decimalType));
        }
        if (type instanceof CharType charType) {
            return WriteMapping.sliceMapping("CHAR(" + charType.getLength() + ")", charWriteFunction());
        }
        if (type instanceof VarcharType varcharType) {
            String dataType = varcharType.isUnbounded()
                    ? "CLOB"
                    : "VARCHAR(" + varcharType.getBoundedLength() + ")";
            return WriteMapping.sliceMapping(dataType, varcharWriteFunction());
        }
        if (type == VARBINARY) {
            return WriteMapping.sliceMapping("VARBINARY", varbinaryWriteFunction());
        }
        if (type instanceof TimeType timeType) {
            if (timeType.getPrecision() > 3) {
                throw new TrinoException(NOT_SUPPORTED, "DAMENG TIME supports at most millisecond precision: " + type.getDisplayName());
            }
            return WriteMapping.longMapping("TIME", timeWriteFunctionUsingSqlTime());
        }
        if (type instanceof TimestampType timestampType) {
            if (timestampType.getPrecision() > TimestampType.MAX_SHORT_PRECISION) {
                throw new TrinoException(NOT_SUPPORTED, "DAMENG TIMESTAMP supports at most microsecond precision: " + type.getDisplayName());
            }
            return WriteMapping.longMapping("TIMESTAMP", timestampWriteFunctionUsingSqlTimestamp(timestampType));
        }
        throw new TrinoException(NOT_SUPPORTED, "Unsupported DAMENG column type: " + type.getDisplayName());
    }

    @Override
    protected Optional<List<String>> getTableTypes()
    {
        return Optional.of(List.of("TABLE", "VIEW", "MATERIALIZED VIEW"));
    }

    @Override
    protected boolean filterRemoteSchema(String schemaName)
    {
        return schemaName != null
                && super.filterRemoteSchema(schemaName)
                && !SYSTEM_SCHEMAS.contains(schemaName.toUpperCase(Locale.ENGLISH));
    }

    private static DecimalType decimalType(JdbcTypeHandle typeHandle)
    {
        int precision = typeHandle.columnSize().filter(value -> value > 0).orElse(38);
        precision = Math.min(precision, MAX_PRECISION);
        int rawScale = typeHandle.decimalDigits()
                .filter(value -> value >= 0)
                .orElse(0);
        int scale = rawScale <= precision ? rawScale : 0;
        return createDecimalType(precision, scale);
    }

    private static ColumnMapping charColumnMapping(int columnSize)
    {
        if (columnSize > CharType.MAX_LENGTH) {
            return varcharColumnMapping(columnSize);
        }
        int size = Math.max(columnSize, 1);
        CharType charType = createCharType(size);
        return ColumnMapping.sliceMapping(
                charType,
                charReadFunction(charType),
                charWriteFunction(),
                DISABLE_PUSHDOWN);
    }

    private static ColumnMapping varcharColumnMapping(int columnSize)
    {
        if (columnSize <= 0 || columnSize > VarcharType.MAX_LENGTH) {
            return unboundedVarcharMapping();
        }
        VarcharType varcharType = createVarcharType(columnSize);
        return ColumnMapping.sliceMapping(
                varcharType,
                varcharReadFunction(varcharType),
                varcharWriteFunction(),
                DISABLE_PUSHDOWN);
    }

    private static ColumnMapping unboundedVarcharMapping()
    {
        VarcharType varcharType = createUnboundedVarcharType();
        return ColumnMapping.sliceMapping(
                varcharType,
                varcharReadFunction(varcharType),
                varcharWriteFunction(),
                DISABLE_PUSHDOWN);
    }
}
