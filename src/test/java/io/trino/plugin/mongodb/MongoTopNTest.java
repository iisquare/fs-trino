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
    void testNativeSortAndNullPartitionEligibility()
    {
        MongoSortItem ascendingNullsFirst = new MongoSortItem("a", BIGINT, true, true);
        MongoSortItem descendingNullsLast = new MongoSortItem("b", BIGINT, false, false);
        MongoSortItem ascendingNullsLast = new MongoSortItem("a", BIGINT, true, false);
        MongoSortItem descendingNullsFirst = new MongoSortItem("b", BIGINT, false, true);

        assertTrue(MongoTopN.usesNativeNullOrdering(List.of(ascendingNullsFirst, descendingNullsLast)));
        assertFalse(MongoTopN.usesNativeNullOrdering(List.of(ascendingNullsLast)));

        assertTrue(MongoTopN.canPartitionNativeNullOrdering(List.of(ascendingNullsLast)));
        assertTrue(MongoTopN.canPartitionNativeNullOrdering(List.of(ascendingNullsLast, descendingNullsLast)));
        assertTrue(MongoTopN.canPartitionNativeNullOrdering(List.of(descendingNullsFirst)));
        assertFalse(MongoTopN.canPartitionNativeNullOrdering(List.of(ascendingNullsFirst, descendingNullsFirst)));
    }

    @Test
    void testNativeNullPartitionPipelineKeepsSqlNullOrderingAndFilter()
    {
        List<Document> pipeline = MongoTopN.buildNativeNullPartitionPipeline(
                new Document("status", "PAID"),
                new Document("_id", 0).append("name", 1),
                List.of(new MongoSortItem("updated_time", BIGINT, true, false)),
                10,
                "documents");

        assertEquals(6, pipeline.size());
        assertEquals(
                new Document("$and", List.of(
                        new Document("status", "PAID"),
                        new Document("updated_time", new Document("$ne", null)))),
                pipeline.get(0).get("$match"));
        assertEquals(new Document("updated_time", 1), pipeline.get(1).get("$sort"));
        assertEquals(10, pipeline.get(2).get("$limit"));

        Document union = pipeline.get(3).get("$unionWith", Document.class);
        assertEquals("documents", union.getString("coll"));
        List<Document> second = union.getList("pipeline", Document.class);
        assertEquals(
                new Document("$and", List.of(
                        new Document("status", "PAID"),
                        new Document("updated_time", null))),
                second.get(0).get("$match"));
        assertEquals(new Document("updated_time", 1), second.get(1).get("$sort"));
        assertEquals(10, second.get(2).get("$limit"));
        assertEquals(10, pipeline.get(4).get("$limit"));
        assertEquals(new Document("_id", 0).append("name", 1), pipeline.get(5).get("$project"));
    }

    @Test
    void testPipelineNormalizesValuesAndNullOrderingForEveryKey()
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
                        new MongoSortItem("a", INTEGER, true, false),
                        new MongoSortItem("b", VARCHAR, false, true)),
                5,
                List.of(projected));

        assertEquals(6, pipeline.size());
        assertEquals(new Document("status", "PAID"), pipeline.get(0).get("$match"));

        Document normalizedFields = pipeline.get(1).get("$addFields", Document.class);
        assertEquals(2, normalizedFields.size());
        assertTrue(normalizedFields.containsKey("__fs_mongodb_topn_value_0"));
        assertTrue(normalizedFields.containsKey("__fs_mongodb_topn_value_1"));
        assertEquals("$cond", ((Document) normalizedFields.get("__fs_mongodb_topn_value_0")).keySet().iterator().next());
        assertEquals("$cond", ((Document) normalizedFields.get("__fs_mongodb_topn_value_1")).keySet().iterator().next());

        Document markerFields = pipeline.get(2).get("$addFields", Document.class);
        assertEquals(2, markerFields.size());
        assertTrue(markerFields.containsKey("__fs_mongodb_topn_null_0"));
        assertTrue(markerFields.containsKey("__fs_mongodb_topn_null_1"));
        assertEquals(
                new Document("$cond", List.of(
                        new Document("$in", List.of(
                                new Document("$type", "$__fs_mongodb_topn_value_0"),
                                List.of("null", "missing"))),
                        1,
                        0)),
                markerFields.get("__fs_mongodb_topn_null_0"));

        Document sort = pipeline.get(3).get("$sort", Document.class);
        assertEquals(
                List.of(
                        "__fs_mongodb_topn_null_0",
                        "__fs_mongodb_topn_value_0",
                        "__fs_mongodb_topn_null_1",
                        "__fs_mongodb_topn_value_1"),
                List.copyOf(sort.keySet()));
        assertEquals(1, sort.get("__fs_mongodb_topn_null_0")); // ASC NULLS LAST: non-null marker first
        assertEquals(1, sort.get("__fs_mongodb_topn_value_0"));
        assertEquals(-1, sort.get("__fs_mongodb_topn_null_1")); // DESC NULLS FIRST: null marker first
        assertEquals(-1, sort.get("__fs_mongodb_topn_value_1"));
        assertEquals(5, pipeline.get(4).get("$limit"));
        assertEquals(new Document("_id", 0).append("name", 1), pipeline.get(5).get("$project"));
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
                List.of(new MongoSortItem("a", INTEGER, true, false)),
                10,
                List.of(collision));

        Document markerFields = pipeline.get(1).get("$addFields", Document.class);
        assertTrue(markerFields.containsKey("__fs_mongodb_topn_null_0_"));
        assertFalse(markerFields.containsKey("__fs_mongodb_topn_null_0"));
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
                new MongoSortItem("age", INTEGER, true, false),
                new MongoSortItem("name", VARCHAR, false, true)), top20.sortItems());
        assertTrue(top20.hasTopN());

        MongoTableHandle top5 = MongoTopN.apply(top20, 5, sortItems, assignments).orElseThrow();
        assertEquals(OptionalInt.of(5), top5.limit());
        assertEquals(top20.sortItems(), top5.sortItems());

        // Re-applying a looser, already satisfied TopN must be a no-op or the
        // optimizer can call applyTopN repeatedly without making progress.
        assertTrue(MongoTopN.apply(top5, 10, sortItems, assignments).isEmpty());
    }

    @Test
    void testApplyPreservesLikePredicates()
    {
        MongoColumnHandle age = new MongoColumnHandle(
                "age",
                List.of(),
                INTEGER,
                false,
                false,
                Optional.empty());
        MongoLikePredicate like = new MongoLikePredicate("name", "\\A[A-Z][\\s\\S]*\\z");
        MongoTableHandle table = new MongoTableHandle(
                new SchemaTableName("db", "people"),
                new RemoteTableName("db", "people"),
                Optional.empty(),
                TupleDomain.all(),
                Set.of(),
                OptionalInt.empty(),
                List.of(),
                Optional.empty(),
                List.of(like));

        MongoTableHandle top = MongoTopN.apply(
                        table,
                        10,
                        List.of(new SortItem("age", SortOrder.ASC_NULLS_LAST)),
                        Map.of("age", age))
                .orElseThrow();

        assertEquals(List.of(like), top.likePredicates());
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
