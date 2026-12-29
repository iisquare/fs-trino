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
import io.trino.spi.Plugin;
import io.trino.spi.connector.ConnectorFactory;
import io.trino.spi.type.Type;

import java.util.Set;

import static io.trino.plugin.mongodb.ObjectIdType.MONGO_OBJECT_ID;

/**
 * Registers the patched MongoDB connector under {@code fs_mongodb}.
 * <p>
 * Its SQL type is {@code FsObjectId}, so the official {@code mongodb}
 * plugin can stay installed and register {@code ObjectId} at the same time.
 */
public class FsMongoPlugin
        implements Plugin
{
    @Override
    public Iterable<Type> getTypes()
    {
        return ImmutableList.of(MONGO_OBJECT_ID);
    }

    @Override
    public Set<Class<?>> getFunctions()
    {
        return ImmutableSet.of(ObjectIdFunctions.class);
    }

    @Override
    public Iterable<ConnectorFactory> getConnectorFactories()
    {
        return ImmutableList.of(new MongoConnectorFactory("fs_mongodb"));
    }
}
