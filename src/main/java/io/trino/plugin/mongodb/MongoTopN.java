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
import io.trino.spi.type.DecimalType;
import io.trino.spi.type.Type;
import io.trino.spi.type.VarcharType;
import org.bson.Document;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static io.trino.spi.type.BigintType.BIGINT;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.DateType.DATE;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.SmallintType.SMALLINT;
import static io.trino.spi.type.TimestampType.TIMESTAMP_MILLIS;
import static io.trino.spi.type.TimestampWithTimeZoneType.TIMESTAMP_TZ_MILLIS;
import static io.trino.spi.type.TinyintType.TINYINT;
import static java.util.Objects.requireNonNull;

/**
 * Builds MongoDB queries for TopN pushdown.
 * <p>
 * Only types whose BSON comparison agrees with Trino for every supported value
 * are accepted. Unsupported types simply remain ordered by Trino.
 */
final class MongoTopN
{
    private static final String NULL_MARKER_PREFIX = "__fs_mongodb_topn_null_";

    private MongoTopN() {}

    static boolean isSupportedType(Type type)
    {
        return type == BOOLEAN
                || type == TINYINT
                || type == SMALLINT
                || type == INTEGER
                || type == BIGINT
                || type instanceof VarcharType
                || type instanceof DecimalType
                || type == DATE
                || type == TIMESTAMP_MILLIS
                || type == TIMESTAMP_TZ_MILLIS
                || type instanceof ObjectIdType;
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
                handle.aggregation()));
    }

    static boolean usesNativeNullOrdering(List<MongoSortItem> sortItems)
    {
        return sortItems.stream().allMatch(MongoSortItem::nativeNullOrderingMatches);
    }

    static Document buildNativeSort(List<MongoSortItem> sortItems)
    {
        Document sort = new Document();
        for (MongoSortItem item : sortItems) {
            sort.append(item.field(), item.direction());
        }
        return sort;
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
        List<String> nullMarkers = new ArrayList<>(sortItems.size());
        Document nullMarkerFields = new Document();
        for (int index = 0; index < sortItems.size(); index++) {
            String marker = uniqueMarkerName(index, reservedTopLevelFields);
            nullMarkers.add(marker);
            nullMarkerFields.append(marker, nullMarkerExpression(sortItems.get(index).field()));
        }
        pipeline.add(new Document("$addFields", nullMarkerFields));

        Document sort = new Document();
        for (int index = 0; index < sortItems.size(); index++) {
            MongoSortItem item = sortItems.get(index);
            sort.append(nullMarkers.get(index), item.nullDirection());
            sort.append(item.field(), item.direction());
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

    private static String uniqueMarkerName(int index, Set<String> reservedTopLevelFields)
    {
        String marker = NULL_MARKER_PREFIX + index;
        while (reservedTopLevelFields.contains(marker)) {
            marker += "_";
        }
        return marker;
    }

    private static Document nullMarkerExpression(String field)
    {
        // Missing and explicit null both decode to Trino NULL and must occupy
        // the same position in a multi-key sort.
        Document type = new Document("$type", "$" + field);
        Document isNull = new Document("$in", List.of(type, List.of("null", "missing")));
        return new Document("$cond", List.of(isNull, 1, 0));
    }
}
