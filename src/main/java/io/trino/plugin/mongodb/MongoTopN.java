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

import com.google.common.collect.ImmutableSet;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.SortItem;
import io.trino.spi.type.Type;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static java.util.Objects.requireNonNull;

/**
 * Builds MongoDB aggregation pipelines for TopN pushdown.
 * <p>
 * Values are normalized before sorting so weak-schema documents use the same
 * scalar values and null placement as Trino. Unsupported types remain ordered
 * by Trino.
 */
final class MongoTopN
{
    private static final String NORMALIZED_VALUE_PREFIX = "__fs_mongodb_topn_value_";
    private static final String NULL_MARKER_PREFIX = "__fs_mongodb_topn_null_";

    private MongoTopN() {}

    static boolean isSupportedType(Type type)
    {
        return MongoValueNormalizer.supportsOrdering(type);
    }

    static Optional<MongoTableHandle> apply(
            MongoTableHandle handle,
            long topNCount,
            List<SortItem> sortItems,
            Map<String, ColumnHandle> assignments)
    {
        requireNonNull(handle, "handle is null");
        requireNonNull(sortItems, "sortItems is null");
        requireNonNull(assignments, "assignments is null");

        // MongoDB cursor.limit(0) means no limit, and its driver limit is an int.
        if (handle.hasAggregation() || sortItems.isEmpty() || topNCount <= 0 || topNCount > Integer.MAX_VALUE) {
            return Optional.empty();
        }

        List<MongoSortItem> newSortItems = new ArrayList<>(sortItems.size());
        Set<String> sortFields = new HashSet<>();
        for (SortItem sortItem : sortItems) {
            ColumnHandle assignment = assignments.get(sortItem.getName());
            if (!(assignment instanceof MongoColumnHandle column)
                    || !isSupportedType(column.type())
                    || column.getQualifiedName().indexOf('$') >= 0) {
                return Optional.empty();
            }
            String field = column.getQualifiedName();
            if (!sortFields.add(field)) {
                // Conflicting directions for the same field are not useful and
                // make the pushed ordering harder to reason about.
                return Optional.empty();
            }
            newSortItems.add(new MongoSortItem(
                    field,
                    column.type(),
                    sortItem.getSortOrder().isAscending(),
                    sortItem.getSortOrder().isNullsFirst()));
        }

        if (!handle.sortItems().isEmpty()) {
            if (!handle.sortItems().equals(newSortItems)
                    || (handle.limit().isPresent() && handle.limit().getAsInt() <= topNCount)) {
                return Optional.empty();
            }
        }
        else if (handle.limit().isPresent()) {
            // A plain limit may belong to an inner query. Do not move an outer
            // TopN below that row boundary by reusing the same scan.
            return Optional.empty();
        }

        return Optional.of(new MongoTableHandle(
                handle.schemaTableName(),
                handle.remoteTableName(),
                handle.filter(),
                handle.constraint(),
                handle.projectedColumns(),
                OptionalInt.of(Math.toIntExact(topNCount)),
                List.copyOf(newSortItems),
                handle.aggregation(),
                handle.likePredicates()));
    }

    static boolean usesNativeNullOrdering(List<MongoSortItem> sortItems)
    {
        return sortItems.stream().allMatch(MongoSortItem::nativeNullOrderingMatches);
    }

    static boolean canPartitionNativeNullOrdering(List<MongoSortItem> sortItems)
    {
        return !sortItems.isEmpty()
                && !sortItems.getFirst().nativeNullOrderingMatches()
                && sortItems.stream().skip(1).allMatch(MongoSortItem::nativeNullOrderingMatches);
    }

    static Document buildNativeSort(List<MongoSortItem> sortItems)
    {
        Document sort = new Document();
        for (MongoSortItem item : sortItems) {
            sort.append(item.field(), item.direction());
        }
        return sort;
    }

    /**
     * Builds two disjoint, index-friendly branches when the leading key needs
     * nulls on the side opposite MongoDB's native order. The first branch emits
     * the SQL-leading side, the union branch emits the remainder, and the outer
     * limit preserves that concatenation order.
     */
    static List<Document> buildNativeNullPartitionPipeline(
            Document filter,
            Document projection,
            List<MongoSortItem> sortItems,
            int limit,
            String collectionName)
    {
        requireNonNull(filter, "filter is null");
        requireNonNull(projection, "projection is null");
        requireNonNull(sortItems, "sortItems is null");
        requireNonNull(collectionName, "collectionName is null");
        if (!canPartitionNativeNullOrdering(sortItems)) {
            throw new IllegalArgumentException("sort keys are not eligible for native null partitioning");
        }

        MongoSortItem leading = sortItems.getFirst();
        // $ne:null matches existing non-null values (including missing-field
        // exclusion) and can still drive an index-backed sort in MongoDB.
        Document nonNull = new Document(leading.field(), new Document("$ne", null));
        Document isNull = new Document(leading.field(), null);
        Document sort = buildNativeSort(sortItems);

        // ASC NULLS LAST: non-null rows first. DESC NULLS FIRST: null rows first.
        Document firstCondition = leading.ascending() ? nonNull : isNull;
        Document remainingCondition = leading.ascending() ? isNull : nonNull;

        List<Document> branch = new ArrayList<>();
        branch.add(new Document("$match", combine(filter, firstCondition)));
        branch.add(new Document("$sort", sort));
        branch.add(new Document("$limit", limit));

        List<Document> secondBranch = List.of(
                new Document("$match", combine(filter, remainingCondition)),
                new Document("$sort", sort),
                new Document("$limit", limit));

        List<Document> pipeline = new ArrayList<>();
        pipeline.addAll(branch);
        pipeline.add(new Document(
                "$unionWith",
                new Document("coll", collectionName)
                        .append("pipeline", secondBranch)));
        pipeline.add(new Document("$limit", limit));
        pipeline.add(new Document("$project", projection));
        return pipeline;
    }

    private static Document combine(Document filter, Document condition)
    {
        if (filter.isEmpty()) {
            return condition;
        }
        return new Document("$and", List.of(filter, condition));
    }

    static List<Document> buildPipeline(
            Document filter,
            Document projection,
            List<MongoSortItem> sortItems,
            int limit,
            Collection<MongoColumnHandle> columns)
    {
        requireNonNull(filter, "filter is null");
        requireNonNull(projection, "projection is null");
        requireNonNull(sortItems, "sortItems is null");
        requireNonNull(columns, "columns is null");

        List<Document> pipeline = new ArrayList<>();
        if (!filter.isEmpty()) {
            pipeline.add(new Document("$match", filter));
        }

        Set<String> reservedTopLevelFields = reservedTopLevelFields(sortItems, columns);
        List<String> normalizedValues = new ArrayList<>(sortItems.size());
        Document normalizedFields = new Document();
        for (int index = 0; index < sortItems.size(); index++) {
            MongoSortItem item = sortItems.get(index);
            String normalizedValue = uniqueFieldName(NORMALIZED_VALUE_PREFIX + index, reservedTopLevelFields);
            normalizedValues.add(normalizedValue);
            normalizedFields.append(
                    normalizedValue,
                    MongoValueNormalizer.normalizedValue(item.field(), item.type()));
        }
        pipeline.add(new Document("$addFields", normalizedFields));

        List<String> nullMarkers = new ArrayList<>(sortItems.size());
        Document nullMarkerFields = new Document();
        for (int index = 0; index < sortItems.size(); index++) {
            String marker = uniqueFieldName(NULL_MARKER_PREFIX + index, reservedTopLevelFields);
            nullMarkers.add(marker);
            nullMarkerFields.append(marker, nullMarkerExpression(normalizedValues.get(index)));
        }
        pipeline.add(new Document("$addFields", nullMarkerFields));

        Document sort = new Document();
        for (int index = 0; index < sortItems.size(); index++) {
            MongoSortItem item = sortItems.get(index);
            sort.append(nullMarkers.get(index), item.nullDirection());
            sort.append(normalizedValues.get(index), item.direction());
        }
        pipeline.add(new Document("$sort", sort));
        pipeline.add(new Document("$limit", limit));
        pipeline.add(new Document("$project", projection));
        return pipeline;
    }

    private static Set<String> reservedTopLevelFields(List<MongoSortItem> sortItems, Collection<MongoColumnHandle> columns)
    {
        ImmutableSet.Builder<String> builder = ImmutableSet.builder();
        for (MongoColumnHandle column : columns) {
            builder.add(topLevelField(column.baseName()));
            builder.add(topLevelField(column.getQualifiedName()));
        }
        for (MongoSortItem item : sortItems) {
            builder.add(topLevelField(item.field()));
        }
        return builder.build();
    }

    private static String topLevelField(String path)
    {
        int separator = path.indexOf('.');
        return separator < 0 ? path : path.substring(0, separator);
    }

    private static String uniqueFieldName(String candidate, Set<String> reservedTopLevelFields)
    {
        String field = candidate;
        while (reservedTopLevelFields.contains(field)) {
            field += "_";
        }
        return field;
    }

    private static Document nullMarkerExpression(String normalizedField)
    {
        // Invalid, missing and explicit null values all normalize to SQL NULL and
        // must occupy the same position in a multi-key sort.
        Document type = new Document("$type", "$" + normalizedField);
        Document isNull = new Document("$in", List.of(type, List.of("null", "missing")));
        return new Document("$cond", List.of(isNull, 1, 0));
    }
}
