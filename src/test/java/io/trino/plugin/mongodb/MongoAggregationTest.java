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

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoAggregationTest
{
    @Test
    void testCountAllAndCountColumnPipelineAlwaysReturnsOneRow()
    {
        MongoAggregation aggregation = new MongoAggregation(List.of(
                new MongoAggregateColumn("count_all", Optional.empty()),
                new MongoAggregateColumn("count_name", Optional.of("name")),
                new MongoAggregateColumn("min_amount", MongoAggregateColumn.Kind.MIN, Optional.of("amount")),
                new MongoAggregateColumn("max_amount", MongoAggregateColumn.Kind.MAX, Optional.of("amount"))));
        List<Document> pipeline = aggregation.buildPipeline(new Document("status", "PAID"));

        assertEquals(3, pipeline.size());
        assertEquals(new Document("status", "PAID"), pipeline.get(0).get("$match"));

        Document facet = pipeline.get(1).get("$facet", Document.class);
        Document groupStage = (Document) ((List<?>) facet.get("__fs_mongodb_count_results")).get(0);
        Document group = groupStage.get("$group", Document.class);
        assertEquals(new Document("$sum", 1), group.get("count_all"));
        assertTrue(group.get("count_name", Document.class).containsKey("$sum"));
        assertEquals(new Document("$min", "$amount"), group.get("min_amount"));
        assertEquals(new Document("$max", "$amount"), group.get("max_amount"));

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
                new MongoAggregateColumn("count_all", Optional.empty())))
                .buildPipeline(new Document());
        assertEquals(2, pipeline.size());
        assertTrue(pipeline.get(0).containsKey("$facet"));
    }

    @Test
    void testGroupedCountUsesNullNormalizedKeys()
    {
        MongoAggregation aggregation = new MongoAggregation(
                List.of(new MongoGroupKey("grp", "grp")),
                List.of(new MongoAggregateColumn("count_all", Optional.empty())));
        List<Document> pipeline = aggregation.buildPipeline(new Document());

        assertEquals(2, pipeline.size());
        Document group = pipeline.get(0).get("$group", Document.class);
        Document groupId = group.get("_id", Document.class);
        assertEquals(
                new Document("$ifNull", Arrays.asList("$grp", null)),
                groupId.get("g0"));
        assertEquals(new Document("$sum", 1), group.get("count_all"));

        Document projection = pipeline.get(1).get("$project", Document.class);
        assertEquals("$_id.g0", projection.get("grp"));
        assertEquals(1, projection.get("count_all"));
    }
}
