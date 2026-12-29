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

import io.trino.spi.type.TypeDescriptor;
import org.junit.jupiter.api.Test;

import static io.trino.plugin.mongodb.ObjectIdType.MONGO_OBJECT_ID;
import static io.trino.plugin.mongodb.ObjectIdType.isObjectIdTypeName;
import static io.trino.plugin.mongodb.ObjectIdType.metadataTypeName;
import static io.trino.spi.type.IntegerType.INTEGER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FsObjectIdTypeTest
{
    @Test
    void testSqlTypeNameIsIsolatedFromOfficialObjectId()
    {
        assertEquals("FsObjectId", MONGO_OBJECT_ID.getDisplayName());
        assertEquals(new TypeDescriptor("FsObjectId"), MONGO_OBJECT_ID.getTypeDescriptor());
        assertNotEquals(new TypeDescriptor("ObjectId"), MONGO_OBJECT_ID.getTypeDescriptor());
    }

    @Test
    void testMetadataKeepsOfficialCompatibleTypeName()
    {
        assertEquals("ObjectId", metadataTypeName(MONGO_OBJECT_ID));
        assertEquals("integer", metadataTypeName(INTEGER));
        assertTrue(isObjectIdTypeName("ObjectId"));
        assertTrue(isObjectIdTypeName("objectid"));
        assertTrue(isObjectIdTypeName("FsObjectId"));
        assertFalse(isObjectIdTypeName("varchar"));
    }
}
