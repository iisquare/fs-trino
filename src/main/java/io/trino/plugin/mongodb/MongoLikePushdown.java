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
import io.trino.spi.expression.ConnectorExpression;
import io.trino.spi.expression.Constant;
import io.trino.spi.expression.Variable;
import io.trino.spi.type.VarcharType;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static io.trino.spi.expression.StandardFunctions.LIKE_FUNCTION_NAME;

final class MongoLikePushdown
{
    private MongoLikePushdown() {}

    static Optional<MongoLikePredicate> translate(
            ConnectorExpression expression,
            Map<String, ColumnHandle> assignments,
            String implicitRowFieldPrefix)
    {
        if (!(expression instanceof Call call)
                || !LIKE_FUNCTION_NAME.equals(call.getFunctionName())) {
            return Optional.empty();
        }

        List<ConnectorExpression> arguments = call.getArguments();
        if (arguments.size() < 2 || arguments.size() > 3
                || !(arguments.get(0) instanceof Variable variable)
                || !(arguments.get(1) instanceof Constant patternConstant)
                || !(patternConstant.getValue() instanceof Slice pattern)) {
            return Optional.empty();
        }

        Optional<Slice> escape = Optional.empty();
        if (arguments.size() == 3) {
            if (!(arguments.get(2) instanceof Constant escapeConstant)
                    || !(escapeConstant.getValue() instanceof Slice escapeSlice)) {
                return Optional.empty();
            }
            escape = Optional.of(escapeSlice);
        }

        if (!(assignments.get(variable.getName()) instanceof MongoColumnHandle column)
                || !supportsColumn(column, implicitRowFieldPrefix)) {
            return Optional.empty();
        }

        return likeToRegex(pattern, escape)
                .map(regex -> new MongoLikePredicate(column.getQualifiedName(), regex));
    }

    static Optional<String> likeToRegex(Slice pattern, Optional<Slice> escape)
    {
        OptionalInt escapeCharacter = OptionalInt.empty();
        if (escape.isPresent()) {
            escapeCharacter = singleEscapeCharacter(escape.get());
            if (escapeCharacter.isEmpty() || escapeCharacter.getAsInt() == 0) {
                return Optional.empty();
            }
        }

        String patternValue = pattern.toStringUtf8();
        StringBuilder regex = new StringBuilder("\\A");
        boolean escaped = false;
        for (int position = 0; position < patternValue.length(); ) {
            int codePoint = patternValue.codePointAt(position);
            position += Character.charCount(codePoint);
            if (codePoint > Character.MAX_VALUE) {
                // Trino 483's LIKE matcher models literals as UTF-16 code units.
                // Keep non-BMP patterns in Trino so results cannot diverge.
                return Optional.empty();
            }

            if (escaped) {
                if (codePoint != '%' && codePoint != '_' && (!escapeCharacter.isPresent() || codePoint != escapeCharacter.getAsInt())) {
                    // Let Trino report an invalid ESCAPE sequence.
                    return Optional.empty();
                }
                if (codePoint == 0) {
                    return Optional.empty();
                }
                appendRegexLiteral(regex, codePoint);
                escaped = false;
                continue;
            }

            if (escapeCharacter.isPresent() && codePoint == escapeCharacter.getAsInt()) {
                escaped = true;
                continue;
            }

            if (codePoint == '%') {
                // SQL wildcards also match line terminators. Avoid relying on
                // PCRE dotall options, which vary across MongoDB releases.
                regex.append("[\\s\\S]*");
            }
            else if (codePoint == '_') {
                regex.append("[\\s\\S]");
            }
            else {
                if (codePoint == 0) {
                    // BSON regular expressions cannot contain a literal NUL.
                    return Optional.empty();
                }
                appendRegexLiteral(regex, codePoint);
            }
        }

        if (escaped) {
            return Optional.empty();
        }
        return Optional.of(regex.append("\\z").toString());
    }

    private static boolean supportsColumn(MongoColumnHandle column, String implicitRowFieldPrefix)
    {
        return column.type() instanceof VarcharType
                && !column.dbRefField()
                && column.getQualifiedName().indexOf('$') < 0
                && column.dereferenceNames().stream()
                .noneMatch(name -> TypeUtils.isImplicitRowField(name, implicitRowFieldPrefix));
    }

    private static OptionalInt singleEscapeCharacter(Slice value)
    {
        String string = value.toStringUtf8();
        // Match Trino's escape validation exactly: non-BMP characters are
        // rejected by the engine and therefore must not be pushed down.
        if (string.length() != 1) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(string.charAt(0));
    }

    private static void appendRegexLiteral(StringBuilder regex, int codePoint)
    {
        switch (codePoint) {
            case '\\', '^', '$', '.', '|', '?', '*', '+', '(', ')', '[', ']', '{', '}' ->
                    regex.append('\\').append((char) codePoint);
            default -> regex.appendCodePoint(codePoint);
        }
    }
}
