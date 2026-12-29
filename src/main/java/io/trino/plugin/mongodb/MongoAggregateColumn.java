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

import java.util.Optional;

import static java.util.Objects.requireNonNull;

/**
 * One pushed-down scalar aggregate.
 *
 * @param sourceField empty for count(*), otherwise the Mongo field counted by count(column)
 */
public record MongoAggregateColumn(String outputField, Kind kind, Optional<String> sourceField)
{
    public MongoAggregateColumn(String outputField, Optional<String> sourceField)
    {
        this(outputField, sourceField.isPresent() ? Kind.COUNT : Kind.COUNT_ALL, sourceField);
    }

    public MongoAggregateColumn
    {
        requireNonNull(outputField, "outputField is null");
        requireNonNull(kind, "kind is null");
        requireNonNull(sourceField, "sourceField is null");
        if (kind == Kind.COUNT_ALL && sourceField.isPresent()) {
            throw new IllegalArgumentException("COUNT_ALL must not have a source field");
        }
        if (kind != Kind.COUNT_ALL && sourceField.isEmpty()) {
            throw new IllegalArgumentException(kind + " requires a source field");
        }
    }

    public enum Kind
    {
        COUNT_ALL,
        COUNT,
        MIN,
        MAX
    }
}
