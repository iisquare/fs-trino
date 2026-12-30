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
import io.trino.spi.predicate.Domain;
import io.trino.spi.predicate.Range;
import io.trino.spi.predicate.TupleDomain;
import io.trino.spi.predicate.ValueSet;
import io.trino.spi.type.Type;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoFilterPushdownTest
{
    private static final MongoColumnHandle ID = column("id", INTEGER);
    private static final MongoColumnHandle NAME = column("name", VARCHAR);
    private static final MongoColumnHandle STATUS = column("status", VARCHAR);

    @Test
    void testEmptyDomainNeverMatches()
    {
        assertEquals(
                new Document("$expr", false),
                MongoSession.buildQuery(TupleDomain.none()));
    }

    @Test
    void testEqualityInAndNullDomains()
    {
        assertEquals(
                checked(ID, new Document("id", new Document("$eq", 1L))),
                query(ID, Domain.singleValue(INTEGER, 1L)));
        assertEquals(
                checked(ID, new Document("id", new Document("$in", List.of(1L, 2L)))),
                query(ID, Domain.multipleValues(INTEGER, List.of(1L, 2L))));
        assertEquals(
                checked(STATUS, new Document("status", new Document("$in", List.of("NEW", "PAID")))),
                query(STATUS, Domain.multipleValues(VARCHAR, List.of(utf8Slice("NEW"), utf8Slice("PAID")))));
        assertEquals(
                new Document(
                        "$or",
                        List.of(
                                decodedNull(ID),
                                checked(ID, new Document("id", new Document("$in", List.of(1L, 2L)))))),
                query(ID, Domain.multipleValues(INTEGER, List.of(1L, 2L), true)));
        assertEquals(
                decodedNull(NAME),
                query(NAME, Domain.onlyNull(VARCHAR)));
        assertEquals(
                new Document(
                        "$and",
                        List.of(
                                new Document("name", new Document("$ne", null)),
                                compatible(NAME))),
                query(NAME, Domain.notNull(VARCHAR)));
    }

    @Test
    void testRangeBetweenAndMultipleColumns()
    {
        Domain between = Domain.create(
                ValueSet.ofRanges(Range.range(INTEGER, 10L, true, 20L, false)),
                false);
        assertEquals(
                checked(ID, new Document("id", new Document("$gte", 10L).append("$lt", 20L))),
                query(ID, between));

        Domain notIn = Domain.create(
                ValueSet.ofRanges(Range.lessThan(INTEGER, 1L), Range.greaterThan(INTEGER, 2L)),
                false);
        assertEquals(
                checked(
                        ID,
                        new Document(
                                "$or",
                                List.of(
                                        new Document("id", new Document("$lt", 1L)),
                                        new Document("id", new Document("$gt", 2L))))),
                query(ID, notIn));

        TupleDomain<ColumnHandle> tupleDomain = TupleDomain.withColumnDomains(Map.of(
                ID, Domain.multipleValues(INTEGER, List.of(1L, 2L)),
                STATUS, Domain.singleValue(VARCHAR, utf8Slice("PAID"))));
        Document query = MongoSession.buildQuery(tupleDomain);
        List<?> conditions = query.getList("$and", Object.class);
        assertEquals(2, conditions.size());
        assertTrue(conditions.contains(checked(ID, new Document("id", new Document("$in", List.of(1L, 2L))))));
        assertTrue(conditions.contains(checked(STATUS, new Document("status", new Document("$eq", "PAID")))));
    }

    @Test
    void testLikeIsCombinedWithTupleDomainFilters()
    {
        MongoLikePredicate like = new MongoLikePredicate("name", "\\Afoo[\\s\\S]*\\z");
        MongoTableHandle handle = new MongoTableHandle(
                new SchemaTableName("db", "table"),
                new RemoteTableName("db", "table"),
                Optional.empty(),
                TupleDomain.withColumnDomains(Map.of(ID, Domain.multipleValues(INTEGER, List.of(1L, 2L)))),
                Set.of(ID, NAME),
                OptionalInt.empty(),
                List.of(),
                Optional.empty(),
                List.of(like));

        assertEquals(
                new Document(
                        "$and",
                        List.of(
                                like.toMongoFilter(),
                                checked(ID, new Document("id", new Document("$in", List.of(1L, 2L)))))),
                MongoSession.buildFilter(handle));
    }

    @Test
    void testNullableDomainMatchesValuesDecodedAsNull()
    {
        Domain nullablePaid = Domain.singleValue(VARCHAR, utf8Slice("PAID"), true);

        assertEquals(
                new Document(
                        "$or",
                        List.of(
                                decodedNull(STATUS),
                                checked(STATUS, new Document("status", new Document("$eq", "PAID"))))),
                query(STATUS, nullablePaid));
    }

    private static Document query(MongoColumnHandle column, Domain domain)
    {
        return MongoSession.buildQuery(TupleDomain.withColumnDomains(Map.of(column, domain)));
    }

    private static Document checked(MongoColumnHandle column, Document predicate)
    {
        return new Document("$and", List.of(predicate, compatible(column)));
    }

    private static Document compatible(MongoColumnHandle column)
    {
        return new Document(
                "$expr",
                new Document(
                        "$ne",
                        Arrays.asList(MongoValueNormalizer.normalizedValue(column.getQualifiedName(), column.type()), null)));
    }

    private static Document decodedNull(MongoColumnHandle column)
    {
        return new Document(
                "$expr",
                new Document(
                        "$eq",
                        Arrays.asList(MongoValueNormalizer.normalizedValue(column.getQualifiedName(), column.type()), null)));
    }

    private static MongoColumnHandle column(String name, Type type)
    {
        return new MongoColumnHandle(name, List.of(), type, false, false, Optional.empty());
    }
}
