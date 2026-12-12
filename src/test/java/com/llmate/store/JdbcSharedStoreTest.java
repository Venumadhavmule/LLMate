package com.llmate.store;

import org.h2.jdbcx.JdbcDataSource;

/** The shared contract on H2 (PostgreSQL mode); set LLMATE_TEST_JDBC_URL to run it on a real PostgreSQL as well. */
class JdbcSharedStoreTest extends SharedStoreContract {

    private final SharedStore store;

    JdbcSharedStoreTest() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:llmate" + System.nanoTime() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        store = new JdbcSharedStore(ds);
    }

    @Override
    protected SharedStore store() {
        return store;
    }
}
