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

import com.fasterxml.jackson.annotation.JsonCreator;
import io.airlift.slice.Slice;
import io.trino.spi.block.Block;
import io.trino.spi.block.BlockBuilder;
import io.trino.spi.block.VariableWidthBlock;
import io.trino.spi.block.VariableWidthBlockBuilder;
import io.trino.spi.type.AbstractVariableWidthType;
import io.trino.spi.type.SqlVarbinary;
import io.trino.spi.type.Type;
import io.trino.spi.type.TypeDescriptor;
import io.trino.spi.type.TypeOperatorDeclaration;
import io.trino.spi.type.TypeOperators;

public class ObjectIdType
        extends AbstractVariableWidthType
{
    // PATCH(fs-trino): use a connector-specific SQL type name so fs_mongodb can coexist with the official mongodb plugin
    public static final String TYPE_NAME = "FsObjectId";
    private static final String METADATA_TYPE_NAME = "ObjectId";

    private static final TypeOperatorDeclaration TYPE_OPERATOR_DECLARATION = TypeOperatorDeclaration.builder(Slice.class)
            .addOperators(DEFAULT_READ_OPERATORS)
            .addOperators(DEFAULT_COMPARABLE_OPERATORS)
            .addOperators(DEFAULT_ORDERING_OPERATORS)
            .build();

    public static final ObjectIdType MONGO_OBJECT_ID = new ObjectIdType();
    // Keep the upstream field name for the vendored connector implementation.
    public static final ObjectIdType OBJECT_ID = MONGO_OBJECT_ID;

    @JsonCreator
    public ObjectIdType()
    {
        super(new TypeDescriptor(TYPE_NAME), Slice.class);
    }

    @Override
    public String getDisplayName()
    {
        return TYPE_NAME;
    }

    /**
     * Mongo's schema collection historically stores this as {@code ObjectId}.
     * Keep that wire name so the official mongodb connector can still read
     * metadata written by fs_mongodb, while SQL exposes {@code FsObjectId}.
     */
    public static String metadataTypeName(Type type)
    {
        return type instanceof ObjectIdType ? METADATA_TYPE_NAME : type.getDisplayName();
    }

    public static boolean isObjectIdTypeName(String typeName)
    {
        return TYPE_NAME.equalsIgnoreCase(typeName) || METADATA_TYPE_NAME.equalsIgnoreCase(typeName);
    }

    @Override
    public boolean isComparable()
    {
        return true;
    }

    @Override
    public boolean isOrderable()
    {
        return true;
    }

    @Override
    public TypeOperatorDeclaration getTypeOperatorDeclaration(TypeOperators typeOperators)
    {
        return TYPE_OPERATOR_DECLARATION;
    }

    @Override
    public Object getObjectValue(Block block, int position)
    {
        if (block.isNull(position)) {
            return null;
        }

        // TODO: There's no way to represent string value of a custom type
        return new SqlVarbinary(getSlice(block, position).getBytes());
    }

    @Override
    public Slice getSlice(Block block, int position)
    {
        VariableWidthBlock valueBlock = (VariableWidthBlock) block.getUnderlyingValueBlock();
        int valuePosition = block.getUnderlyingValuePosition(position);
        return valueBlock.getSlice(valuePosition);
    }

    @Override
    public void writeSlice(BlockBuilder blockBuilder, Slice value)
    {
        writeSlice(blockBuilder, value, 0, value.length());
    }

    @Override
    public void writeSlice(BlockBuilder blockBuilder, Slice value, int offset, int length)
    {
        ((VariableWidthBlockBuilder) blockBuilder).writeEntry(value, offset, length);
    }
}
