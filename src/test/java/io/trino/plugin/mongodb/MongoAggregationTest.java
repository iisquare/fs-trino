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
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.DecimalType.createDecimalType;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoAggregationTest
{
    @Test
    void testCountAllAndCountColumnPipelineAlwaysReturnsOneRow()
    {
        MongoAggregation aggregation = new MongoAggregation(List.of(
                new MongoAggregateColumn("count_all", MongoAggregateColumn.Kind.COUNT_ALL, Optional.empty(), BIGINT),
                new MongoAggregateColumn("count_name", MongoAggregateColumn.Kind.COUNT, Optional.of("name"), VARCHAR),
                new MongoAggregateColumn("min_amount", MongoAggregateColumn.Kind.MIN, Optional.of("amount"), createDecimalType(18, 2)),
                new MongoAggregateColumn("max_amount", MongoAggregateColumn.Kind.MAX, Optional.of("amount"), createDecimalType(18, 2))));
        List<Document> pipeline = aggregation.buildPipeline(new Document("status", "PAID"));

        assertEquals(3, pipeline.size());
        assertEquals(new Document("status", "PAID"), pipeline.get(0).get("$match"));

        Document facet = pipeline.get(1).get("$facet", Document.class);
        Document groupStage = (Document) ((List<?>) facet.get("__fs_mongodb_count_results")).get(0);
        Document group = groupStage.get("$group", Document.class);
        assertEquals(new Document("$sum", 1), group.get("count_all"));
        Document countName = group.get("count_name", Document.class);
        assertEquals("$cond", countName.get("$sum", Document.class).keySet().iterator().next());
        assertEquals("$cond", group.get("min_amount", Document.class).get("$min", Document.class).keySet().iterator().next());
        assertEquals("$cond", group.get("max_amount", Document.class).get("$max", Document.class).keySet().iterator().next());

        Document projection = pipeline.get(2).get("$project", Document.class);
        assertEquals(0, projection.get("_id"));
        assertTrue(projection.get("count_all", Document.class).containsKey("$ifNull"));
        assertTrue(projection.get("count_name", Document.class).containsKey("$ifNull"));
        assertTrue(projection.get("min_amount", Document.class).containsKey("$ifNull"));
        assertTrue(projection.get("max_amount", Document.class).containsKey("$ifNull"));
    }

    @Test
    void testEmptyFilterOmitsMatchStage()
    {
        List<Document> pipeline = new MongoAggregation(List.of(
                new MongoAggregateColumn("count_all", MongoAggregateColumn.Kind.COUNT_ALL, Optional.empty(), BIGINT)))
                .buildPipeline(new Document());
        assertEquals(2, pipeline.size());
        assertTrue(pipeline.get(0).containsKey("$facet"));
    }

    @Test
    void testGroupedCountUsesNullNormalizedKeys()
    {
        MongoAggregation aggregation = new MongoAggregation(
                List.of(new MongoGroupKey("grp", "grp", VARCHAR)),
                List.of(new MongoAggregateColumn("count_all", MongoAggregateColumn.Kind.COUNT_ALL, Optional.empty(), BIGINT)));
        List<Document> pipeline = aggregation.buildPipeline(new Document());

        assertEquals(2, pipeline.size());
        Document group = pipeline.get(0).get("$group", Document.class);
        Document groupId = group.get("_id", Document.class);
        Document normalizedGroup = groupId.get("g0", Document.class);
        assertTrue(normalizedGroup.containsKey("$ifNull"));
        List<?> ifNull = normalizedGroup.getList("$ifNull", Object.class);
        assertEquals(null, ifNull.get(1));
        assertEquals("$cond", ((Document) ifNull.get(0)).keySet().iterator().next());
        assertEquals(new Document("$sum", 1), group.get("count_all"));

        Document projection = pipeline.get(1).get("$project", Document.class);
        assertEquals("$_id.g0", projection.get("grp"));
        assertEquals(1, projection.get("count_all"));
    }
}
