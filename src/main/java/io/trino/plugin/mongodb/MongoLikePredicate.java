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

import java.util.List;

import static com.google.common.base.Preconditions.checkArgument;
import static java.util.Objects.requireNonNull;

/**
 * A SQL LIKE predicate translated to an anchored MongoDB regular expression.
 * The BSON type check prevents a regex query from matching a string nested in
 * an array, which the Trino reader would expose as NULL for a VARCHAR column.
 */
record MongoLikePredicate(String field, String regex)
{
    MongoLikePredicate
    {
        requireNonNull(field, "field is null");
        requireNonNull(regex, "regex is null");
        checkArgument(!field.isEmpty() && field.indexOf('$') < 0, "field is not queryable: %s", field);
    }

    Document toMongoFilter()
    {
        Document stringType = new Document("$type", "$" + field);
        Document requireString = new Document(
                "$expr",
                new Document("$eq", List.of(stringType, "string")));
        return new Document(field, new Document("$regex", regex))
                .append("$expr", requireString.get("$expr"));
    }
}
