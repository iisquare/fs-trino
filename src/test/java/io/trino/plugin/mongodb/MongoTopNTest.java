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

import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.connector.SortItem;
import io.trino.spi.connector.SortOrder;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.type.ArrayType;
import io.trino.spi.type.CharType;
import io.trino.spi.type.DecimalType;
import io.trino.spi.type.TimeType;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static io.trino.plugin.mongodb.ObjectIdType.OBJECT_ID;
import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.DoubleType.DOUBLE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.RealType.REAL;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoTopNTest
{
    @Test
    void testSupportedTypesAreExactOrderingSubset()
    {
        assertTrue(MongoTopN.isSupportedType(BOOLEAN));
        assertTrue(MongoTopN.isSupportedType(INTEGER));
        assertTrue(MongoTopN.isSupportedType(BIGINT));
        assertTrue(MongoTopN.isSupportedType(VARCHAR));
        assertTrue(MongoTopN.isSupportedType(DecimalType.createDecimalType(18, 2)));
        assertTrue(MongoTopN.isSupportedType(DATE));
        assertTrue(MongoTopN.isSupportedType(TIMESTAMP_MILLIS));
        assertTrue(MongoTopN.isSupportedType(OBJECT_ID));

        // These types either have different BSON ordering (floating point
        // NaN, CHAR padding, time-of-day wrapping) or are structured values.
        assertFalse(MongoTopN.isSupportedType(DOUBLE));
        assertFalse(MongoTopN.isSupportedType(REAL));
        assertFalse(MongoTopN.isSupportedType(CharType.createCharType(8)));
        assertFalse(MongoTopN.isSupportedType(TimeType.TIME_MILLIS));
        assertFalse(MongoTopN.isSupportedType(new ArrayType(INTEGER)));
    }

    @Test
    void testNativeNullOrderingDetection()
    {
        assertTrue(new MongoSortItem("a", true, true).nativeNullOrderingMatches());
        assertTrue(new MongoSortItem("a", false, false).nativeNullOrderingMatches());
        assertFalse(new MongoSortItem("a", true, false).nativeNullOrderingMatches());
        assertFalse(new MongoSortItem("a", false, true).nativeNullOrderingMatches());
        assertFalse(MongoTopN.usesNativeNullOrdering(List.of(
                new MongoSortItem("a", true, true),
                new MongoSortItem("b", true, false))));
    }

    @Test
    void testNativeSortPreservesKeyOrderAndDirection()
    {
        Document sort = MongoTopN.buildNativeSort(List.of(
                new MongoSortItem("age", false, false),
                new MongoSortItem("name", true, true)));
        assertEquals(List.of("age", "name"), List.copyOf(sort.keySet()));
        assertEquals(-1, sort.get("age"));
        assertEquals(1, sort.get("name"));
    }

    @Test
    void testPipelineNormalizesNullOrderingForEveryKey()
    {
        MongoColumnHandle projected = new MongoColumnHandle(
                "name",
                List.of(),
                VARCHAR,
                false,
                false,
                Optional.empty());
        List<Document> pipeline = MongoTopN.buildPipeline(
                new Document("status", "PAID"),
                new Document("_id", 0).append("name", 1),
                List.of(
                        new MongoSortItem("a", true, false),
                        new MongoSortItem("b", false, true)),
                5,
                List.of(projected));

        assertEquals(5, pipeline.size());
        assertEquals(new Document("status", "PAID"), pipeline.get(0).get("$match"));

        Document addedFields = pipeline.get(1).get("$addFields", Document.class);
        assertEquals(2, addedFields.size());
        assertTrue(addedFields.containsKey("__fs_mongodb_topn_null_0"));
        assertTrue(addedFields.containsKey("__fs_mongodb_topn_null_1"));
        assertEquals(
                new Document("$cond", List.of(
                        new Document("$in", List.of(
                                new Document("$type", "$a"),
                                List.of("null", "missing"))),
                        1,
                        0)),
                addedFields.get("__fs_mongodb_topn_null_0"));

        Document sort = pipeline.get(2).get("$sort", Document.class);
        assertEquals(
                List.of("__fs_mongodb_topn_null_0", "a", "__fs_mongodb_topn_null_1", "b"),
                List.copyOf(sort.keySet()));
        assertEquals(1, sort.get("__fs_mongodb_topn_null_0")); // ASC NULLS LAST: non-null marker first
        assertEquals(1, sort.get("a"));
        assertEquals(-1, sort.get("__fs_mongodb_topn_null_1")); // DESC NULLS FIRST: null marker first
        assertEquals(-1, sort.get("b"));
        assertEquals(5, pipeline.get(3).get("$limit"));
        assertEquals(new Document("_id", 0).append("name", 1), pipeline.get(4).get("$project"));
    }

    @Test
    void testPipelineDoesNotOverwriteProjectedMarkerNamedField()
    {
        MongoColumnHandle collision = new MongoColumnHandle(
                "__fs_mongodb_topn_null_0",
                List.of(),
                INTEGER,
                false,
                false,
                Optional.empty());
        List<Document> pipeline = MongoTopN.buildPipeline(
                new Document(),
                new Document("_id", 0).append("__fs_mongodb_topn_null_0", 1),
                List.of(new MongoSortItem("a", true, false)),
                10,
                List.of(collision));

        Document addedFields = pipeline.get(0).get("$addFields", Document.class);
        assertTrue(addedFields.containsKey("__fs_mongodb_topn_null_0_"));
        assertFalse(addedFields.containsKey("__fs_mongodb_topn_null_0"));
    }

    @Test
    void testApplyBuildsGuaranteedTopNHandleAndCanTightenIt()
    {
        MongoColumnHandle age = new MongoColumnHandle(
                "age",
                List.of(),
                INTEGER,
                false,
                false,
                Optional.empty());
        MongoColumnHandle name = new MongoColumnHandle(
                "name",
                List.of(),
                VARCHAR,
                false,
                false,
                Optional.empty());
        MongoTableHandle table = new MongoTableHandle(
                new SchemaTableName("db", "people"),
                new RemoteTableName("db", "people"),
                Optional.empty());
        List<SortItem> sortItems = List.of(
                new SortItem("age", SortOrder.ASC_NULLS_LAST),
                new SortItem("name", SortOrder.DESC_NULLS_FIRST));
        Map<String, ColumnHandle> assignments = Map.of("age", age, "name", name);

        MongoTableHandle top20 = MongoTopN.apply(table, 20, sortItems, assignments).orElseThrow();
        assertEquals(OptionalInt.of(20), top20.limit());
        assertEquals(List.of(
                new MongoSortItem("age", true, false),
                new MongoSortItem("name", false, true)), top20.sortItems());
        assertTrue(top20.hasTopN());

        MongoTableHandle top5 = MongoTopN.apply(top20, 5, sortItems, assignments).orElseThrow();
        assertEquals(OptionalInt.of(5), top5.limit());
        assertEquals(top20.sortItems(), top5.sortItems());

        // Re-applying a looser, already satisfied TopN must be a no-op or the
        // optimizer can call applyTopN repeatedly without making progress.
        assertTrue(MongoTopN.apply(top5, 10, sortItems, assignments).isEmpty());
    }

    @Test
    void testApplyFallsBackForUnsupportedTypeAndInnerLimit()
    {
        MongoColumnHandle doubleColumn = new MongoColumnHandle(
                "score",
                List.of(),
                DOUBLE,
                false,
                false,
                Optional.empty());
        MongoTableHandle table = new MongoTableHandle(
                new SchemaTableName("db", "scores"),
                new RemoteTableName("db", "scores"),
                Optional.empty());
        assertTrue(MongoTopN.apply(
                table,
                10,
                List.of(new SortItem("score", SortOrder.ASC_NULLS_LAST)),
                Map.of("score", doubleColumn)).isEmpty());

        MongoTableHandle limited = new MongoTableHandle(
                new SchemaTableName("db", "scores"),
                new RemoteTableName("db", "scores"),
                Optional.empty(),
                TupleDomain.all(),
                Set.of(),
                OptionalInt.of(5),
                List.of());
        MongoColumnHandle integerColumn = new MongoColumnHandle(
                "score",
                List.of(),
                INTEGER,
                false,
                false,
                Optional.empty());
        assertTrue(MongoTopN.apply(
                limited,
                10,
                List.of(new SortItem("score", SortOrder.ASC_NULLS_LAST)),
                Map.of("score", integerColumn)).isEmpty());

        MongoTableHandle unscoped = new MongoTableHandle(
                new SchemaTableName("db", "scores"),
                new RemoteTableName("db", "scores"),
                Optional.empty());
        List<SortItem> supportedSort = List.of(new SortItem("score", SortOrder.ASC_NULLS_LAST));
        Map<String, ColumnHandle> supportedAssignments = Map.of("score", integerColumn);
        assertTrue(MongoTopN.apply(unscoped, 0, supportedSort, supportedAssignments).isEmpty());
        assertTrue(MongoTopN.apply(unscoped, (long) Integer.MAX_VALUE + 1, supportedSort, supportedAssignments).isEmpty());
    }
}
