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

import io.airlift.slice.Slice;
import io.trino.spi.connector.ColumnHandle;
import io.trino.spi.expression.Call;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.Variable;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import static io.airlift.slice.Slices.utf8Slice;
import static io.trino.spi.expression.StandardFunctions.LIKE_FUNCTION_NAME;
import static io.trino.spi.type.BooleanType.BOOLEAN;
import static io.trino.spi.type.IntegerType.INTEGER;
import static io.trino.spi.type.VarcharType.VARCHAR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MongoLikePushdownTest
{
    @Test
    void testWildcardsAreAnchoredAndMatchLineTerminators()
    {
        String regex = likeToRegex("a%b_c");

        assertEquals("\\Aa[\\s\\S]*b[\\s\\S]c\\z", regex);
        assertTrue(Pattern.compile(regex).matcher("a\r\nzb😀c").matches());
        assertFalse(Pattern.compile(regex).matcher("xazyb😀c").matches());
        assertFalse(Pattern.compile(regex).matcher("a\r\nzb😀cd").matches());
    }

    @Test
    void testRegexMetacharactersAreLiteral()
    {
        String literal = ".^$|?*+()[]{}\\";
        String regex = likeToRegex(literal);

        assertTrue(Pattern.compile(regex).matcher(literal).matches());
        assertFalse(Pattern.compile(regex).matcher("x").matches());
        assertEquals("\\Aabc\\z", likeToRegex("abc"));
    }

    @Test
    void testExplicitEscapeAndLiteralBackslash()
    {
        String regex = likeToRegex("100!% off!_x!!", Optional.of(utf8Slice("!"))).orElseThrow();

        assertTrue(Pattern.compile(regex).matcher("100% off_x!").matches());
        assertFalse(Pattern.compile(regex).matcher("1000 offyx!").matches());

        String noEscape = likeToRegex("a\\b", Optional.empty()).orElseThrow();
        assertTrue(Pattern.compile(noEscape).matcher("a\\b").matches());
        assertFalse(Pattern.compile(noEscape).matcher("ab").matches());
    }

    @Test
    void testBmpUnicodeAndUnsupportedNonBmpCharacters()
    {
        String regex = likeToRegex("张%三");

        assertTrue(Pattern.compile(regex).matcher("张abc三").matches());
        assertFalse(Pattern.compile(regex).matcher("张abc四").matches());

        // Trino 483 models LIKE literals as UTF-16 code units and rejects
        // non-BMP escape characters, so these patterns must remain in Trino.
        assertTrue(likeToRegex("a😀%b", Optional.empty()).isEmpty());
        assertTrue(likeToRegex("a%", Optional.of(utf8Slice("😀"))).isEmpty());
    }

    @Test
    void testUnsafeOrInvalidPatternsRemainInTrino()
    {
        assertTrue(likeToRegex("abc!", Optional.of(utf8Slice("!"))).isEmpty());
        assertTrue(likeToRegex("abc!x", Optional.of(utf8Slice("!"))).isEmpty());
        assertTrue(likeToRegex("abc", Optional.of(utf8Slice(""))).isEmpty());
        assertTrue(likeToRegex("abc", Optional.of(utf8Slice("!!"))).isEmpty());
        assertTrue(likeToRegex("a\0b", Optional.empty()).isEmpty());
    }

    @Test
    void testTranslateLikeCall()
    {
        MongoColumnHandle column = new MongoColumnHandle(
                "profile",
                List.of("name"),
                VARCHAR,
                false,
                false,
                Optional.empty());
        Call call = new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(
                        new Variable("name", VARCHAR),
                        new Constant(utf8Slice("a%c"), VARCHAR),
                        new Constant(utf8Slice("!"), VARCHAR)));

        MongoLikePredicate predicate = MongoLikePushdown.translate(
                        call,
                        Map.of("name", column),
                        "_pos_")
                .orElseThrow();

        assertEquals("profile.name", predicate.field());
        assertEquals("\\Aa[\\s\\S]*c\\z", predicate.regex());
        Document expected = new Document("profile.name", new Document("$regex", "\\Aa[\\s\\S]*c\\z"))
                .append(
                        "$expr",
                        new Document("$eq", List.of(new Document("$type", "$profile.name"), "string")));
        assertEquals(expected, predicate.toMongoFilter());
    }

    @Test
    void testUnsupportedColumnsAndArgumentsRemainInTrino()
    {
        Call call = likeCall(new Variable("value", VARCHAR));
        Map<String, ColumnHandle> integerAssignment = Map.of(
                "value",
                new MongoColumnHandle("value", List.of(), INTEGER, false, false, Optional.empty()));
        assertTrue(MongoLikePushdown.translate(call, integerAssignment, "_pos_").isEmpty());

        Map<String, ColumnHandle> dbRefAssignment = Map.of(
                "value",
                new MongoColumnHandle("ref", List.of("id"), VARCHAR, false, true, Optional.empty()));
        assertTrue(MongoLikePushdown.translate(call, dbRefAssignment, "_pos_").isEmpty());

        Map<String, ColumnHandle> implicitRowAssignment = Map.of(
                "value",
                new MongoColumnHandle("items", List.of("_pos_1"), VARCHAR, false, false, Optional.empty()));
        assertTrue(MongoLikePushdown.translate(call, implicitRowAssignment, "_pos_").isEmpty());

        Call dynamicPattern = new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(
                        new Variable("value", VARCHAR),
                        new Variable("pattern", VARCHAR)));
        Map<String, ColumnHandle> stringAssignment = Map.of(
                "value",
                new MongoColumnHandle("value", List.of(), VARCHAR, false, false, Optional.empty()));
        assertTrue(MongoLikePushdown.translate(dynamicPattern, stringAssignment, "_pos_").isEmpty());
    }

    private static Call likeCall(Variable value)
    {
        return new Call(
                BOOLEAN,
                LIKE_FUNCTION_NAME,
                List.of(value, new Constant(utf8Slice("a%"), VARCHAR)));
    }

    private static String likeToRegex(String pattern)
    {
        return MongoLikePushdown.likeToRegex(utf8Slice(pattern), Optional.empty()).orElseThrow();
    }

    private static Optional<String> likeToRegex(String pattern, Optional<Slice> escape)
    {
        return MongoLikePushdown.likeToRegex(utf8Slice(pattern), escape);
    }
}
