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

import io.trino.spi.type.CharType;
import io.trino.spi.type.DecimalType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimeType.TIME_MILLIS;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static java.util.Objects.requireNonNull;

/**
 * Keeps MongoDB pushdown expressions aligned with the scalar values exposed by
 * MongoPageSource. Values that cannot be represented losslessly as the declared
 * Trino type are normalized to SQL NULL on both paths.
 */
final class MongoValueNormalizer
{
    static final long MIN_DATE_MILLIS = -2_147_483_649L * 86_400_000L + 1;
    static final long MAX_DATE_MILLIS = 2_147_483_648L * 86_400_000L - 1;
    static final long MIN_TIMESTAMP_MILLIS = Math.ceilDiv(Long.MIN_VALUE, 1000L);
    static final long MAX_TIMESTAMP_MILLIS = Long.MAX_VALUE / 1000L;
    static final long MIN_TIMESTAMP_TZ_MILLIS = -(1L << 51);
    static final long MAX_TIMESTAMP_TZ_MILLIS = (1L << 51) - 1;

    private static final List<String> NUMERIC_TYPES = List.of("int", "long", "double", "decimal");

    private MongoValueNormalizer() {}

    static boolean supportsOrdering(Type type)
    {
        return type == BOOLEAN
                || isIntegerType(type)
                || type instanceof VarcharType
                || type instanceof DecimalType
                || type == DATE
                || type == TIMESTAMP_MILLIS
                || type == TIMESTAMP_TZ_MILLIS
                || type instanceof ObjectIdType;
    }

    static boolean supportsGrouping(Type type)
    {
        return type != DATE && supportsOrdering(type);
    }

    static boolean supportsCounting(Type type)
    {
        return supportsOrdering(type)
                || type == REAL
                || type == DOUBLE
                || type == TIME_MILLIS
                || type instanceof CharType;
    }

    static Document normalizedValue(String field, Type type)
    {
        requireNonNull(field, "field is null");
        requireNonNull(type, "type is null");

        String reference = "$" + field;
        Object valid;
        if (type == BOOLEAN) {
            valid = typeEquals(reference, "bool");
        }
        else if (isIntegerType(type)) {
            valid = validInteger(reference, integerRange(type));
        }
        else if (type instanceof VarcharType || type instanceof CharType) {
            valid = typeEquals(reference, "string");
        }
        else if (type instanceof DecimalType decimalType) {
            valid = validDecimal(reference, decimalType);
        }
        else if (type == DATE) {
            valid = validDate(reference);
        }
        else if (type == TIME_MILLIS) {
            valid = typeEquals(reference, "date");
        }
        else if (type == TIMESTAMP_MILLIS) {
            valid = validTimestamp(reference, MIN_TIMESTAMP_MILLIS, MAX_TIMESTAMP_MILLIS);
        }
        else if (type == TIMESTAMP_TZ_MILLIS) {
            valid = validTimestamp(reference, MIN_TIMESTAMP_TZ_MILLIS, MAX_TIMESTAMP_TZ_MILLIS);
        }
        else if (type instanceof ObjectIdType) {
            valid = typeEquals(reference, "objectId");
        }
        else if (type == REAL || type == DOUBLE) {
            valid = new Document("$in", List.of(typeExpression(reference), NUMERIC_TYPES));
        }
        else {
            throw new IllegalArgumentException("Unsupported value type: " + type);
        }
        return new Document("$cond", Arrays.asList(valid, reference, null));
    }

    /**
     * Mirrors {@link #normalizedValue} for rows decoded by MongoPageSource.
     * Complex and non-pushdown values are left to their existing converters.
     */
    static boolean isCompatible(Type type, Object value)
    {
        if (type == BOOLEAN) {
            return value instanceof Boolean;
        }
        if (isIntegerType(type)) {
            if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
                return withinIntegerRange(((Number) value).longValue(), type);
            }
            BigDecimal decimal = exactDecimal(value);
            return decimal != null && decimalIsIntegral(decimal) && withinIntegerRange(decimal, type);
        }
        if (type instanceof VarcharType || type instanceof CharType) {
            return value instanceof String;
        }
        if (type instanceof DecimalType decimalType) {
            return value instanceof Decimal128 decimal && decimalIsCompatible(decimalType, decimal);
        }
        if (type == DATE) {
            if (!(value instanceof Date date)) {
                return false;
            }
            long millis = date.getTime();
            return millis >= MIN_DATE_MILLIS && millis <= MAX_DATE_MILLIS;
        }
        if (type == TIME_MILLIS) {
            return value instanceof Date;
        }
        if (type == TIMESTAMP_MILLIS || type == TIMESTAMP_TZ_MILLIS) {
            if (!(value instanceof Date date)) {
                return false;
            }
            long millis = date.getTime();
            if (type == TIMESTAMP_MILLIS) {
                return millis >= MIN_TIMESTAMP_MILLIS && millis <= MAX_TIMESTAMP_MILLIS;
            }
            return millis >= MIN_TIMESTAMP_TZ_MILLIS && millis <= MAX_TIMESTAMP_TZ_MILLIS;
        }
        if (type instanceof ObjectIdType) {
            return value instanceof ObjectId;
        }
        if (type == REAL || type == DOUBLE) {
            return value instanceof Number;
        }
        return true;
    }

    private static boolean isIntegerType(Type type)
    {
        return type == TINYINT || type == SMALLINT || type == INTEGER || type == BIGINT;
    }

    private static Object typeEquals(String reference, String expected)
    {
        return new Document("$eq", List.of(typeExpression(reference), expected));
    }

    private static Document typeExpression(String reference)
    {
        return new Document("$type", reference);
    }

    private static Document validInteger(String reference, long[] range)
    {
        Document numeric = new Document("$in", List.of(typeExpression(reference), NUMERIC_TYPES));
        Document withinRange = new Document("$and", List.of(
                new Document("$gte", List.of(reference, range[0])),
                new Document("$lte", List.of(reference, range[1]))));
        Document truncated = new Document("$trunc", reference);
        Document integral = new Document("$eq", List.of(truncated, reference));
        // Keep comparisons and $trunc in lazy branches so strings, objects,
        // infinities and NaN never reach an operator that could reject them.
        Document integralAfterRangeCheck = new Document("$cond", List.of(withinRange, integral, false));
        return new Document("$cond", List.of(numeric, integralAfterRangeCheck, false));
    }

    private static Document validDecimal(String reference, DecimalType type)
    {
        Decimal128 scaleFactor = new Decimal128(BigDecimal.TEN.pow(type.getScale()));
        // abs(value) < 10^(precision-scale) is exact for every Decimal128 value.
        Decimal128 exclusiveUpperBound = new Decimal128(BigDecimal.TEN.pow(type.getPrecision() - type.getScale()));
        Document scaled = new Document("$multiply", List.of(reference, scaleFactor));
        Document exactScale = new Document("$eq", List.of(new Document("$trunc", scaled), scaled));
        Document absoluteValue = new Document("$abs", reference);
        // The lower bound also excludes NaN, whose BSON ordering is below all numbers.
        Document withinRange = new Document("$and", List.of(
                new Document("$gte", List.of(absoluteValue, new Decimal128(BigDecimal.ZERO))),
                new Document("$lt", List.of(absoluteValue, exclusiveUpperBound))));
        Document decimal = new Document("$cond", List.of(withinRange, exactScale, false));
        return new Document("$cond", List.of(typeEquals(reference, "decimal"), decimal, false));
    }

    private static Document validTimestamp(String reference, long minimumMillis, long maximumMillis)
    {
        Document withinRange = new Document("$and", List.of(
                new Document("$gte", List.of(reference, new Date(minimumMillis))),
                new Document("$lte", List.of(reference, new Date(maximumMillis)))));
        return new Document("$cond", List.of(typeEquals(reference, "date"), withinRange, false));
    }

    private static Document validDate(String reference)
    {
        Document withinRange = new Document("$and", List.of(
                new Document("$gte", List.of(reference, new Date(MIN_DATE_MILLIS))),
                new Document("$lte", List.of(reference, new Date(MAX_DATE_MILLIS)))));
        return new Document("$cond", List.of(typeEquals(reference, "date"), withinRange, false));
    }

    private static long[] integerRange(Type type)
    {
        if (type == TINYINT) {
            return new long[] {Byte.MIN_VALUE, Byte.MAX_VALUE};
        }
        if (type == SMALLINT) {
            return new long[] {Short.MIN_VALUE, Short.MAX_VALUE};
        }
        if (type == INTEGER) {
            return new long[] {Integer.MIN_VALUE, Integer.MAX_VALUE};
        }
        return new long[] {Long.MIN_VALUE, Long.MAX_VALUE};
    }

    private static boolean withinIntegerRange(BigDecimal value, Type type)
    {
        long[] range = integerRange(type);
        return value.compareTo(BigDecimal.valueOf(range[0])) >= 0
                && value.compareTo(BigDecimal.valueOf(range[1])) <= 0;
    }

    private static boolean withinIntegerRange(long value, Type type)
    {
        long[] range = integerRange(type);
        return value >= range[0] && value <= range[1];
    }

    private static boolean decimalIsIntegral(BigDecimal value)
    {
        return value.stripTrailingZeros().scale() <= 0;
    }

    private static BigDecimal exactDecimal(Object value)
    {
        if (!(value instanceof Number number)) {
            return null;
        }
        try {
            if (number instanceof Decimal128 decimal) {
                if (decimal.isNaN() || decimal.isInfinite()) {
                    return null;
                }
                return decimal.bigDecimalValue();
            }
            if (number instanceof Double || number instanceof Float) {
                double doubleValue = number.doubleValue();
                // new BigDecimal(double) uses the exact binary value. valueOf(double)
                // can round a large integral double outside the integer range.
                return Double.isFinite(doubleValue) ? new BigDecimal(doubleValue) : null;
            }
            if (number instanceof BigDecimal decimal) {
                return decimal;
            }
            if (number instanceof BigInteger integer) {
                return new BigDecimal(integer);
            }
            return BigDecimal.valueOf(number.longValue());
        }
        catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    private static boolean decimalIsCompatible(DecimalType type, Decimal128 value)
    {
        if (value.isNaN() || value.isInfinite()) {
            return false;
        }
        try {
            BigDecimal rescaled = value.bigDecimalValue().setScale(type.getScale(), RoundingMode.UNNECESSARY);
            return rescaled.precision() <= type.getPrecision();
        }
        catch (ArithmeticException e) {
            return false;
        }
    }
}
