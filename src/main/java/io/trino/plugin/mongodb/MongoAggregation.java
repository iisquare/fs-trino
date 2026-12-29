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

import com.google.common.collect.ImmutableList;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static java.util.Objects.requireNonNull;

/**
 * Global count aggregation evaluated inside MongoDB.
 */
public record MongoAggregation(
        List<MongoGroupKey> groupKeys,
        List<MongoAggregateColumn> columns)
{
    private static final String COUNT_RESULTS_FIELD = "__fs_mongodb_count_results";

    public MongoAggregation(List<MongoAggregateColumn> columns)
    {
        this(ImmutableList.of(), columns);
    }

    public MongoAggregation
    {
        groupKeys = ImmutableList.copyOf(requireNonNull(groupKeys, "groupKeys is null"));
        columns = ImmutableList.copyOf(requireNonNull(columns, "columns is null"));
        if (columns.isEmpty() && groupKeys.isEmpty()) {
            throw new IllegalArgumentException("aggregation has no grouping keys or aggregate columns");
        }
    }

    List<Document> buildPipeline(Document filter)
    {
        List<Document> pipeline = new ArrayList<>();
        if (!filter.isEmpty()) {
            pipeline.add(new Document("$match", filter));
        }

        Document counts = new Document();
        if (groupKeys.isEmpty()) {
            counts.append("_id", null);
        }
        else {
            Document groupId = new Document();
            for (int index = 0; index < groupKeys.size(); index++) {
                MongoGroupKey groupKey = groupKeys.get(index);
                groupId.append(
                        "g" + index,
                        new Document("$ifNull", Arrays.asList(
                                MongoValueNormalizer.normalizedValue(groupKey.sourceField(), groupKey.type()),
                                null)));
            }
            counts.append("_id", groupId);
        }
        for (MongoAggregateColumn column : columns) {
            counts.append(column.outputField(), aggregateExpression(column));
        }

        if (!groupKeys.isEmpty()) {
            pipeline.add(new Document("$group", counts));
            Document projection = new Document("_id", 0);
            for (int index = 0; index < groupKeys.size(); index++) {
                MongoGroupKey groupKey = groupKeys.get(index);
                projection.append(groupKey.outputField(), "$_id.g" + index);
            }
            for (MongoAggregateColumn column : columns) {
                projection.append(column.outputField(), 1);
            }
            pipeline.add(new Document("$project", projection));
            return pipeline;
        }

        pipeline.add(new Document(
                "$facet",
                new Document(COUNT_RESULTS_FIELD, List.of(new Document("$group", counts)))));

        // $facet always emits one document, including for empty input. Array
        // element zero is absent for an empty group, so default each count to 0.
        Document projection = new Document("_id", 0);
        for (MongoAggregateColumn column : columns) {
            Object defaultValue = switch (column.kind()) {
                case COUNT_ALL, COUNT -> 0L;
                case MIN, MAX -> null;
            };
            projection.append(
                    column.outputField(),
                    new Document("$ifNull", Arrays.asList(
                            new Document("$arrayElemAt", List.of(
                                    "$" + COUNT_RESULTS_FIELD + "." + column.outputField(),
                                    0)),
                            defaultValue)));
        }
        pipeline.add(new Document("$project", projection));
        return pipeline;
    }

    private static Document aggregateExpression(MongoAggregateColumn column)
    {
        Optional<String> sourceField = column.sourceField();
        if (column.kind() == MongoAggregateColumn.Kind.COUNT_ALL) {
            return new Document("$sum", 1);
        }
        Document normalized = MongoValueNormalizer.normalizedValue(sourceField.orElseThrow(), column.type());
        return switch (column.kind()) {
            case COUNT -> {
                yield new Document(
                        "$sum",
                        new Document("$cond", List.of(
                                new Document("$eq", List.of(new Document("$type", normalized), "null")),
                                0,
                                1)));
            }
            case MIN -> new Document("$min", normalized);
            case MAX -> new Document("$max", normalized);
            case COUNT_ALL -> throw new IllegalStateException("COUNT_ALL handled above");
        };
    }

}
