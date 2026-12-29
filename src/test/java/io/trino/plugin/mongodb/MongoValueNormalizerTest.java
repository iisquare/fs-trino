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
package io.trino.plugin.mongodb;

import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Date;

import static io.trino.plugin.mongodb.MongoValueNormalizer.MAX_TIMESTAMP_MILLIS;
import static io.trino.plugin.mongodb.MongoValueNormalizer.MAX_DATE_MILLIS;
import static io.trino.plugin.mongodb.MongoValueNormalizer.MAX_TIMESTAMP_TZ_MILLIS;
import static io.trino.plugin.mongodb.MongoValueNormalizer.MIN_DATE_MILLIS;
import static io.trino.plugin.mongodb.MongoValueNormalizer.MIN_TIMESTAMP_MILLIS;
import static io.trino.plugin.mongodb.MongoValueNormalizer.MIN_TIMESTAMP_TZ_MILLIS;
import static io.trino.plugin.mongodb.ObjectIdType.OBJECT_ID;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DecimalType.createDecimalType;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoValueNormalizerTest
{
    @Test
    void testOnlyLosslessScalarValuesAreAccepted()
    {
        assertTrue(MongoValueNormalizer.isCompatible(VARCHAR, "10"));
        assertFalse(MongoValueNormalizer.isCompatible(VARCHAR, 2));
        assertFalse(MongoValueNormalizer.isCompatible(BOOLEAN, 1));

        assertTrue(MongoValueNormalizer.isCompatible(INTEGER, 42));
        assertTrue(MongoValueNormalizer.isCompatible(INTEGER, 42L));
        assertTrue(MongoValueNormalizer.isCompatible(INTEGER, 42.0d));
        assertTrue(MongoValueNormalizer.isCompatible(INTEGER, new Decimal128(new BigDecimal("42.00"))));
        assertFalse(MongoValueNormalizer.isCompatible(INTEGER, 42.5d));
        assertFalse(MongoValueNormalizer.isCompatible(INTEGER, (long) Integer.MAX_VALUE + 1));
        assertFalse(MongoValueNormalizer.isCompatible(INTEGER, "42"));
        assertTrue(MongoValueNormalizer.isCompatible(BIGINT, 1.0e18d));
        assertTrue(MongoValueNormalizer.isCompatible(BIGINT, (double) Long.MIN_VALUE));
        assertFalse(MongoValueNormalizer.isCompatible(BIGINT, 9.223372036854776e18d));
        assertFalse(MongoValueNormalizer.isCompatible(BIGINT, new Decimal128(new BigDecimal("9223372036854775808"))));

        assertTrue(MongoValueNormalizer.isCompatible(createDecimalType(5, 2), new Decimal128(new BigDecimal("123.45"))));
        assertFalse(MongoValueNormalizer.isCompatible(createDecimalType(5, 2), new Decimal128(new BigDecimal("123.456"))));
        assertFalse(MongoValueNormalizer.isCompatible(createDecimalType(5, 2), new Decimal128(new BigDecimal("1234.5"))));
        assertFalse(MongoValueNormalizer.isCompatible(createDecimalType(5, 2), Decimal128.NaN));
    }

    @Test
    void testTemporalAndObjectIdConversionsAreLossless()
    {
        assertTrue(MongoValueNormalizer.isCompatible(DATE, new Date(MIN_DATE_MILLIS)));
        assertTrue(MongoValueNormalizer.isCompatible(DATE, new Date(MAX_DATE_MILLIS)));
        assertFalse(MongoValueNormalizer.isCompatible(DATE, new Date(MIN_DATE_MILLIS - 1)));
        assertFalse(MongoValueNormalizer.isCompatible(DATE, new Date(MAX_DATE_MILLIS + 1)));
        assertTrue(MongoValueNormalizer.isCompatible(TIMESTAMP_MILLIS, new Date(MIN_TIMESTAMP_MILLIS)));
        assertTrue(MongoValueNormalizer.isCompatible(TIMESTAMP_MILLIS, new Date(MAX_TIMESTAMP_MILLIS)));
        assertFalse(MongoValueNormalizer.isCompatible(TIMESTAMP_MILLIS, new Date(MIN_TIMESTAMP_MILLIS - 1)));
        assertFalse(MongoValueNormalizer.isCompatible(TIMESTAMP_MILLIS, new Date(MAX_TIMESTAMP_MILLIS + 1)));
        assertFalse(MongoValueNormalizer.isCompatible(TIMESTAMP_MILLIS, 1L));
        assertTrue(MongoValueNormalizer.isCompatible(TIMESTAMP_TZ_MILLIS, new Date(MIN_TIMESTAMP_TZ_MILLIS)));
        assertTrue(MongoValueNormalizer.isCompatible(TIMESTAMP_TZ_MILLIS, new Date(MAX_TIMESTAMP_TZ_MILLIS)));
        assertFalse(MongoValueNormalizer.isCompatible(TIMESTAMP_TZ_MILLIS, new Date(MIN_TIMESTAMP_TZ_MILLIS - 1)));
        assertFalse(MongoValueNormalizer.isCompatible(TIMESTAMP_TZ_MILLIS, new Date(MAX_TIMESTAMP_TZ_MILLIS + 1)));
        assertTrue(MongoValueNormalizer.isCompatible(OBJECT_ID, new ObjectId()));
        assertFalse(MongoValueNormalizer.isCompatible(OBJECT_ID, "507f1f77bcf86cd799439011"));
    }

    @Test
    void testPushdownCapabilitiesRemainConservative()
    {
        assertTrue(MongoValueNormalizer.supportsOrdering(VARCHAR));
        assertFalse(MongoValueNormalizer.supportsOrdering(DOUBLE));
        assertTrue(MongoValueNormalizer.supportsGrouping(TIMESTAMP_MILLIS));
        assertFalse(MongoValueNormalizer.supportsGrouping(DATE));
        assertTrue(MongoValueNormalizer.supportsCounting(DOUBLE));
    }

    @Test
    void testNormalizedExpressionAlwaysReturnsSqlNullForIncompatibleValues()
    {
        Document expression = MongoValueNormalizer.normalizedValue("value", INTEGER);
        assertTrue(expression.containsKey("$cond"));
        assertTrue(expression.getList("$cond", Object.class).contains(null));

        Document decimalExpression = MongoValueNormalizer.normalizedValue("amount", createDecimalType(38, 2));
        assertTrue(decimalExpression.containsKey("$cond"));
        assertTrue(decimalExpression.toJson().contains("$trunc"));
    }
}
