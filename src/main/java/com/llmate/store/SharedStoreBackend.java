package com.llmate.store;

import com.llmate.config.LlmateProperties;

/**
 * Plug-in point for another store (JDBC, DynamoDB...): declare a bean of this type and set {@code llmate.store.type=custom}.
 * The returned store is wrapped by {@link GuardedStore} like the built-in ones.
 */
@FunctionalInterface
public interface SharedStoreBackend {
    SharedStore create(LlmateProperties.StoreConfig config);
}
