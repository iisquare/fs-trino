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

import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.predicate.TupleDomain;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.IntegerType.INTEGER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoTableHandleTest
{
    private static final MongoColumnHandle VALUE = new MongoColumnHandle(
            "value",
            List.of(),
            INTEGER,
            false,
            false,
            Optional.empty());

    @Test
    void testFiltersAreNotAcceptedAfterPostScanOperation()
    {
        MongoTableHandle scan = handle(OptionalInt.empty(), List.of(), Optional.empty());
        assertFalse(scan.hasPostScanOperation());

        MongoTableHandle limited = handle(OptionalInt.of(10), List.of(), Optional.empty());
        assertTrue(limited.hasPostScanOperation());
        assertThrows(
                IllegalStateException.class,
                () -> limited.withConstraint(TupleDomain.all()));

        MongoTableHandle topN = handle(
                OptionalInt.of(10),
                List.of(new MongoSortItem("value", INTEGER, true, false)),
                Optional.empty());
        assertTrue(topN.hasPostScanOperation());

        MongoAggregation aggregation = new MongoAggregation(List.of(
                new MongoAggregateColumn("count", MongoAggregateColumn.Kind.COUNT_ALL, Optional.empty(), BIGINT)));
        MongoTableHandle aggregated = handle(OptionalInt.empty(), List.of(), Optional.of(aggregation));
        assertTrue(aggregated.hasPostScanOperation());
    }

    @Test
    void testLikePredicatesSurviveHandleTransforms()
    {
        MongoLikePredicate like = new MongoLikePredicate("value", "\\Aabc[\\s\\S]*\\z");
        MongoTableHandle handle = new MongoTableHandle(
                new SchemaTableName("db", "table"),
                new RemoteTableName("db", "table"),
                Optional.empty(),
                TupleDomain.all(),
                Set.of(VALUE),
                OptionalInt.empty(),
                List.of(),
                Optional.empty(),
                List.of(like));

        assertEquals(List.of(like), handle.withProjectedColumns(Set.of()).likePredicates());
        assertEquals(List.of(like), handle.withConstraint(TupleDomain.all()).likePredicates());

        MongoAggregation aggregation = new MongoAggregation(List.of(
                new MongoAggregateColumn("count", MongoAggregateColumn.Kind.COUNT_ALL, Optional.empty(), BIGINT)));
        assertEquals(List.of(like), handle.withAggregation(aggregation).likePredicates());
    }

    private static MongoTableHandle handle(
            OptionalInt limit,
            List<MongoSortItem> sortItems,
            Optional<MongoAggregation> aggregation)
    {
        return new MongoTableHandle(
                new SchemaTableName("db", "table"),
                new RemoteTableName("db", "table"),
                Optional.empty(),
                TupleDomain.all(),
                Set.of(VALUE),
                limit,
                sortItems,
                aggregation);
    }
}
