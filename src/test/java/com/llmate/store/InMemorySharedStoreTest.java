package com.llmate.store;

class InMemorySharedStoreTest extends SharedStoreContract {
    private final SharedStore store = new InMemorySharedStore();

    @Override
    protected SharedStore store() {
        return store;
    }
}
