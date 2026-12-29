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

import io.trino.spi.type.Type;

import static java.util.Objects.requireNonNull;

/**
 * A MongoDB field sort that has an exact Trino ordering equivalent.
 */
public record MongoSortItem(String field, Type type, boolean ascending, boolean nullsFirst)
{
    public MongoSortItem
    {
        requireNonNull(field, "field is null");
        requireNonNull(type, "type is null");
        if (field.isEmpty()) {
            throw new IllegalArgumentException("field is empty");
        }
    }

    public int direction()
    {
        return ascending ? 1 : -1;
    }

    public int nullDirection()
    {
        return nullsFirst ? -1 : 1;
    }

    /**
     * MongoDB native order places null/missing first for ascending sorts and
     * last for descending sorts.
     */
    public boolean nativeNullOrderingMatches()
    {
        return ascending == nullsFirst;
    }
}
