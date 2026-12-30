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
import com.google.common.collect.ImmutableSet;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.connector.ConnectorTableHandle;
import io.trino.spi.connector.SchemaTableName;
import io.trino.spi.predicate.TupleDomain;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;

public record MongoTableHandle(
        SchemaTableName schemaTableName,
        RemoteTableName remoteTableName,
        Optional<String> filter,
        TupleDomain<ColumnHandle> constraint,
        Set<MongoColumnHandle> projectedColumns,
        OptionalInt limit,
        // PATCH(fs-trino): ORDER BY ... LIMIT TopN pushdown
        List<MongoSortItem> sortItems,
        // PATCH(fs-trino): global aggregate pushdown
        Optional<MongoAggregation> aggregation,
        // PATCH(fs-trino): SQL LIKE pushdown
        List<MongoLikePredicate> likePredicates)
        implements ConnectorTableHandle
{
    public MongoTableHandle(SchemaTableName schemaTableName, RemoteTableName remoteTableName, Optional<String> filter)
    {
        this(
                schemaTableName,
                remoteTableName,
                filter,
                TupleDomain.all(),
                ImmutableSet.of(),
                OptionalInt.empty(),
                ImmutableList.of(),
                Optional.empty(),
                ImmutableList.of());
    }

    public MongoTableHandle(
            SchemaTableName schemaTableName,
            RemoteTableName remoteTableName,
            Optional<String> filter,
            TupleDomain<ColumnHandle> constraint,
            Set<MongoColumnHandle> projectedColumns,
            OptionalInt limit,
            List<MongoSortItem> sortItems)
    {
        this(
                schemaTableName,
                remoteTableName,
                filter,
                constraint,
                projectedColumns,
                limit,
                sortItems,
                Optional.empty(),
                ImmutableList.of());
    }

    public MongoTableHandle(
            SchemaTableName schemaTableName,
            RemoteTableName remoteTableName,
            Optional<String> filter,
            TupleDomain<ColumnHandle> constraint,
            Set<MongoColumnHandle> projectedColumns,
            OptionalInt limit,
            List<MongoSortItem> sortItems,
            Optional<MongoAggregation> aggregation)
    {
        this(
                schemaTableName,
                remoteTableName,
                filter,
                constraint,
                projectedColumns,
                limit,
                sortItems,
                aggregation,
                ImmutableList.of());
    }

    public MongoTableHandle
    {
        requireNonNull(schemaTableName, "schemaTableName is null");
        requireNonNull(remoteTableName, "remoteTableName is null");
        requireNonNull(filter, "filter is null");
        requireNonNull(constraint, "constraint is null");
        projectedColumns = ImmutableSet.copyOf(requireNonNull(projectedColumns, "projectedColumns is null"));
        requireNonNull(limit, "limit is null");
        sortItems = ImmutableList.copyOf(requireNonNull(sortItems, "sortItems is null"));
        requireNonNull(aggregation, "aggregation is null");
        likePredicates = ImmutableList.copyOf(requireNonNull(likePredicates, "likePredicates is null"));
        checkArgument(sortItems.isEmpty() || limit.isPresent(), "sortItems require a limit");
        checkArgument(
                aggregation.isEmpty() || (limit.isEmpty() && sortItems.isEmpty()),
                "aggregation cannot be combined with a limit or sort");
    }

    @Override
    public String toString()
    {
        StringBuilder builder = new StringBuilder();
        builder.append(remoteTableName);
        filter.ifPresent(value -> builder.append(" filter=").append(value));
        if (constraint.isNone()) {
            builder.append(" constraint=FALSE");
        }
        else if (!constraint.isAll()) {
            builder.append(" constraint on ");
            builder.append(constraint.getDomains().orElseThrow().keySet().stream()
                    .map(columnHandle -> ((MongoColumnHandle) columnHandle).baseName())
                    .collect(joining(", ", "[", "]")));
        }
        if (!projectedColumns.isEmpty()) {
            builder.append(" columns=").append(projectedColumns);
        }
        limit.ifPresent(value -> builder.append(" limit=").append(value));
        if (!sortItems.isEmpty()) {
            builder.append(" orderBy=").append(sortItems);
        }
        aggregation.ifPresent(value -> builder.append(" aggregation=").append(value));
        if (!likePredicates.isEmpty()) {
            builder.append(" like=").append(likePredicates);
        }
        return builder.toString();
    }

    public boolean hasTopN()
    {
        return limit.isPresent() && !sortItems.isEmpty();
    }

    public boolean hasAggregation()
    {
        return aggregation.isPresent();
    }

    /**
     * A filter submitted after one of these operations was pushed down belongs
     * after the operation and must remain in Trino. Constraints already stored
     * in this handle are scan-level filters and are intentionally unaffected.
     */
    public boolean hasPostScanOperation()
    {
        return limit.isPresent() || hasTopN() || hasAggregation();
    }

    public MongoTableHandle withProjectedColumns(Set<MongoColumnHandle> projectedColumns)
    {
        return new MongoTableHandle(
                schemaTableName,
                remoteTableName,
                filter,
                constraint,
                projectedColumns,
                limit,
                sortItems,
                aggregation,
                likePredicates);
    }

    public MongoTableHandle withConstraint(TupleDomain<ColumnHandle> constraint)
    {
        checkState(!hasPostScanOperation(), "constraint cannot be added after a post-scan operation");
        return new MongoTableHandle(
                schemaTableName,
                remoteTableName,
                filter,
                constraint,
                projectedColumns,
                limit,
                sortItems,
                aggregation,
                likePredicates);
    }

    public MongoTableHandle withAggregation(MongoAggregation aggregation)
    {
        return new MongoTableHandle(
                schemaTableName,
                remoteTableName,
                filter,
                constraint,
                projectedColumns,
                OptionalInt.empty(),
                ImmutableList.of(),
                Optional.of(requireNonNull(aggregation, "aggregation is null")),
                likePredicates);
    }
}
