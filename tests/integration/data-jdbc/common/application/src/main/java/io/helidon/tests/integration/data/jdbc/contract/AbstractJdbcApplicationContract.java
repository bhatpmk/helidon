/*
 * Copyright (c) 2026 Oracle and/or its affiliates.
 *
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
package io.helidon.tests.integration.data.jdbc.contract;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.function.Consumer;

import javax.sql.DataSource;

import io.helidon.config.Config;
import io.helidon.config.ConfigSources;
import io.helidon.data.DataException;
import io.helidon.data.NoResultException;
import io.helidon.data.NonUniqueResultException;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.data.jdbc.JdbcClientConfig;
import io.helidon.service.registry.ServiceRegistryConfig;
import io.helidon.service.registry.ServiceRegistryManager;
import io.helidon.tests.integration.data.jdbc.application.ContactOperations;
import io.helidon.tests.integration.data.jdbc.application.ContactView;
import io.helidon.tests.integration.data.jdbc.application.TestSql;
import io.helidon.tests.integration.data.jdbc.support.DatabaseFixture;
import io.helidon.tests.integration.data.jdbc.support.SensitiveFailureAssertions;
import io.helidon.tests.integration.data.jdbc.support.TestConfigFactory;
import io.helidon.transaction.Tx;
import io.helidon.transaction.TxException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.InOrder;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Application behavior which every JDBC programming style must satisfy.
 */
public abstract class AbstractJdbcApplicationContract {
    private ServiceRegistryManager manager;
    private ContactOperations contacts;
    private DatabaseFixture database;

    /**
     * Returns the adapter type for one application programming style.
     *
     * @return operations adapter type
     */
    protected abstract Class<? extends ContactOperations> operationsType();

    @BeforeEach
    protected final void setUpApplication() {
        beforeStartApplication();
        manager = ServiceRegistryManager.start();
        database = manager.registry().get(DatabaseFixture.class);
        database.reset();
        contacts = manager.registry().get(operationsType());
    }

    /**
     * Allows a database-specific leaf test to publish dynamic configuration before the registry starts.
     */
    protected void beforeStartApplication() {
    }

    /**
     * Proves both application styles expose equivalent materialized queries,
     * updates, generated keys, and update counts.
     */
    @Test
    protected final void executesTheSharedQueryUpdateAndGeneratedKeyContract() {
        List<ContactView> initial = contacts.findAll();
        assertThat(initial,
                   is(List.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")),
                              new ContactView(2, "beta", Optional.empty()))));
        assertThrows(UnsupportedOperationException.class,
                     () -> initial.add(new ContactView(3, "mutable", Optional.empty())));

        long withEmail = contacts.insert("contract-email", "contract@example.test");
        assertThat(contacts.findByName("contract-email"),
                   is(Optional.of(new ContactView(withEmail,
                                                  "contract-email",
                                                  Optional.of("contract@example.test")))));

        long withoutEmail = contacts.insertWithoutEmail("contract-null");
        assertThat(contacts.findByName("contract-null"),
                   is(Optional.of(new ContactView(withoutEmail, "contract-null", Optional.empty()))));

        long defaultKey = contacts.insertWithDefaultKey("contract-default-key");
        assertThat(contacts.findByName("contract-default-key"),
                   is(Optional.of(new ContactView(defaultKey, "contract-default-key", Optional.empty()))));

        assertThat(contacts.rename(withoutEmail, "contract-renamed"), is(1L));
        assertThat(contacts.rename(Long.MAX_VALUE, "missing"), is(0L));
        assertThat(contacts.findByName("contract-null"), is(Optional.empty()));
        assertThat(contacts.findByName("contract-renamed"),
                   is(Optional.of(new ContactView(withoutEmail, "contract-renamed", Optional.empty()))));
        assertThat(contacts.delete(withoutEmail), is(1L));
        assertThat(contacts.delete(withoutEmail), is(0L));
        assertThat(contacts.renameAll("contract-all"), is(4L));
    }

    /**
     * Proves both application styles apply the same cardinality rules and
     * collapse no-row and SQL-null optional scalar results identically.
     */
    @Test
    protected final void enforcesSharedCardinalityAndSqlNullBehavior() {
        assertThat(contacts.oneByName("alpha"),
                   is(new ContactView(1, "alpha", Optional.of("alpha@example.test"))));
        assertThat(contacts.findByName("missing"), is(Optional.empty()));
        assertThrows(NoResultException.class, () -> contacts.oneByName("missing"));
        assertThrows(NonUniqueResultException.class, contacts::oneFromAll);

        assertThat(contacts.findByEmail("alpha@example.test"),
                   is(List.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")))));
        assertThat(contacts.findByEmail("missing@example.test"), is(List.of()));
        assertThat(contacts.requiredEmail(1), is("alpha@example.test"));
        assertThat(contacts.optionalEmail(1), is(Optional.of("alpha@example.test")));
        assertThat(contacts.optionalEmail(2), is(Optional.empty()));
        assertThat(contacts.optionalEmail(Long.MAX_VALUE), is(Optional.empty()));
        assertThrows(DataException.class, () -> contacts.requiredEmail(2));
    }

    /**
     * Proves SQL, record-label, and cardinality failures release their resources and do not poison the next operation.
     */
    @Test
    protected final void recoversAfterSqlMappingAndCardinalityFailures() {
        DataException sqlFailure = assertThrows(DataException.class, contacts::executeInvalidQuery);
        SensitiveFailureAssertions.assertNoSecrets(sqlFailure, TestSql.INVALID_QUERY_CANARY);
        assertThat(contacts.findByName("alpha"),
                   is(Optional.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")))));

        assertThrows(DataException.class, () -> contacts.missingRecordLabel(1));
        assertThat(contacts.findByName("alpha"),
                   is(Optional.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")))));

        assertThrows(NonUniqueResultException.class, contacts::oneFromAll);
        assertThat(contacts.findByName("alpha"),
                   is(Optional.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")))));
    }

    /**
     * Proves driver constraint and truncation failures hide bound canaries and permit a successful follow-up query.
     */
    @Test
    protected final void sanitizesDatabaseConstraintAndTruncationFailuresAndRecovers() {
        String duplicateEmail = "private-duplicate-email-canary@example.test";
        contacts.insert("first-unique", duplicateEmail);
        DataException uniqueFailure = assertThrows(DataException.class,
                                                   () -> contacts.insert("second-unique", duplicateEmail));
        SensitiveFailureAssertions.assertNoSecrets(uniqueFailure, duplicateEmail);
        assertThat(contacts.findByName("alpha"),
                   is(Optional.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")))));

        String nullEmailCanary = "private-null-name-canary@example.test";
        DataException notNullFailure = assertThrows(DataException.class,
                                                    () -> contacts.insertNullName(nullEmailCanary));
        SensitiveFailureAssertions.assertNoSecrets(notNullFailure, nullEmailCanary);
        assertThat(contacts.findByName("alpha"),
                   is(Optional.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")))));

        String oversizedName = "private-oversized-name-canary-" + "x".repeat(80);
        DataException truncationFailure = assertThrows(DataException.class,
                                                       () -> contacts.insert(oversizedName, "oversized@example.test"));
        SensitiveFailureAssertions.assertNoSecrets(truncationFailure, oversizedName);
        assertThat(contacts.findByName("alpha"),
                   is(Optional.of(new ContactView(1, "alpha", Optional.of("alpha@example.test")))));
    }

    /**
     * Proves declarative and imperative operations commit and roll back the same independently observed database state.
     */
    @Test
    protected final void exposesEquivalentCommittedStateAcrossLocalTransactions() {
        Tx.transaction(Tx.Type.REQUIRED, () -> {
            contacts.insert("contract-committed", "committed@example.test");
            return null;
        });
        ContactView committed = database.committedByName("contract-committed").orElseThrow();
        assertThat(committed,
                   is(new ContactView(committed.id(), "contract-committed", Optional.of("committed@example.test"))));

        assertThrows(TxException.class, () -> Tx.transaction(Tx.Type.REQUIRED, () -> {
            contacts.insert("contract-rolled-back", "rolled-back@example.test");
            throw new IllegalStateException("force rollback");
        }));
        assertThat(database.committedByName("contract-rolled-back"), is(Optional.empty()));
    }

    @Test
    protected final void fetchesAllRowsWithASmallFetchSize() throws SQLException {
        for (int index = 0; index < 8; index++) {
            contacts.insertWithoutEmail("fetch-window-" + index);
        }
        List<ContactView> expected = contacts.findAll();
        assertThat(expected.size(), is(10));

        Config connectionConfig = manager.registry().get(Config.class).get("data.clients.jdbc.0.connection");
        String url = connectionConfig.get("url").asString().get();
        boolean mysql = url.startsWith("jdbc:mysql:");
        Properties connectionProperties = new Properties();
        connectionProperties.setProperty("user", connectionConfig.get("username").asString().get());
        connectionProperties.setProperty("password", connectionConfig.get("password").asString().get());
        if (mysql) {
            assertThat("Shared MySQL fixture URL", url, not(containsString("useCursorFetch=")));
            connectionProperties.setProperty("useCursorFetch", "true");
        }
        List<Integer> appliedFetchSizes = new ArrayList<>();
        List<Integer> appliedTimeouts = new ArrayList<>();
        DataSource observedSource = mock(DataSource.class);
        when(observedSource.getConnection()).thenAnswer(_ -> {
            Connection realConnection = DriverManager.getConnection(url, connectionProperties);
            Connection observedConnection = mock(Connection.class, delegatesTo(realConnection));
            doAnswer(_ -> {
                PreparedStatement realStatement = realConnection.prepareStatement(TestSql.FIND_ALL);
                PreparedStatement observedStatement = mock(PreparedStatement.class, delegatesTo(realStatement));
                doAnswer(_ -> {
                    appliedFetchSizes.add(realStatement.getFetchSize());
                    appliedTimeouts.add(realStatement.getQueryTimeout());
                    return realStatement.execute();
                }).when(observedStatement).execute();
                return observedStatement;
            }).when(observedConnection).prepareStatement(TestSql.FIND_ALL);
            return observedConnection;
        });

        Config statementConfig = Config.just(ConfigSources.create(Map.of(
                "properties.jdbc.statement.fetch-size", "9",
                "properties.jdbc.statement.query-timeout", "PT12S")));
        JdbcClientConfig observedConfig = JdbcClientConfig.builder()
                .config(statementConfig)
                .dataSource(observedSource)
                .buildPrototype();
        withClient(observedConfig, observedContacts -> {
            JdbcClient client = manager.registry().get(JdbcClient.class);
            Tx.transaction(Tx.Type.REQUIRED, () -> {
                String fetchCounterSql = "SHOW SESSION STATUS LIKE 'Com_stmt_fetch'";
                JdbcClient.RowMapper<Long> counter = row -> row.get(2, Long.class);
                long before = mysql ? client.create(fetchCounterSql).fetchSize(0).map(counter).one() : 0;
                assertThat("Rows from the method with a fetch size override",
                           observedContacts.findAllWithSmallFetchSize(), is(expected));
                if (mysql) {
                    long after = client.create(fetchCounterSql).fetchSize(0).map(counter).one();
                    assertThat("MySQL cursor fetches for ten rows with a fetch size of two",
                               after - before,
                               greaterThanOrEqualTo(5L));
                }
                assertThat("Rows from the next method using the client settings",
                           observedContacts.findAll(), is(expected));
                return null;
            });
            assertThat("Driver fetch sizes for the overriding method followed by the plain method",
                       appliedFetchSizes, is(List.of(2, 9)));
            assertThat("Driver timeouts for the overriding method followed by the plain method",
                       appliedTimeouts, is(List.of(12, 12)));
        });
    }

    @Test
    protected final void rollsBackAfterAJoinedStatementSetupFailure() throws SQLException {
        Config source = manager.registry().get(Config.class).get("data.clients.jdbc.0.connection");
        String url = source.get("url").asString().get();
        String username = source.get("username").asString().get();
        String password = source.get("password").asString().get();
        String inserted = "joined-setup-rollback";
        String driverDetail = "private timeout setter detail";
        SQLException injected = new SQLException(driverDetail, "HY000", 7321);

        try (Connection physical = DriverManager.getConnection(url, username, password);
             PreparedStatement query = physical.prepareStatement(TestSql.FIND_BY_NAME)) {
            PreparedStatement failingQuery = mock(PreparedStatement.class, delegatesTo(query));
            doAnswer(_ -> {
                assertThat("Driver fetch size when the timeout setter fails", query.getFetchSize(), is(2));
                throw injected;
            }).when(failingQuery).setQueryTimeout(4);

            Connection observed = mock(Connection.class, delegatesTo(physical));
            doReturn(failingQuery).when(observed).prepareStatement(TestSql.FIND_BY_NAME);
            DataSource observedSource = mock(DataSource.class);
            when(observedSource.getConnection()).thenReturn(observed);
            JdbcClientConfig observedConfig = JdbcClientConfig.builder()
                    .dataSource(observedSource)
                    .statementFetchSize(2)
                    .statementQueryTimeout(Duration.ofSeconds(4))
                    .buildPrototype();

            withClient(observedConfig, observedContacts -> {
                TxException outer = assertThrows(TxException.class, () -> Tx.transaction(Tx.Type.REQUIRED, () -> {
                    assertThat("Generated key before the joined failure",
                               observedContacts.insertWithoutEmail(inserted), greaterThan(0L));
                    TxException joined = assertThrows(TxException.class,
                                                      () -> Tx.transaction(Tx.Type.REQUIRED,
                                                                           () -> observedContacts.findByName(inserted)),
                                                      "Joined query with a failing timeout setter");
                    assertThat(joined.getCause(), instanceOf(DataException.class));
                    assertThat(joined.getCause().getCause(), instanceOf(SQLException.class));
                    SQLException safe = (SQLException) joined.getCause().getCause();
                    assertThat("SQL state from the injected timeout failure",
                               safe.getSQLState(), is(injected.getSQLState()));
                    assertThat("Vendor code from the injected timeout failure",
                               safe.getErrorCode(), is(injected.getErrorCode()));
                    SensitiveFailureAssertions.assertNoSecrets(joined, driverDetail, inserted, TestSql.FIND_BY_NAME);

                    verify(observed, never()).close();
                    return null;
                }), "Outer transaction marked for rollback by the caught joined failure");
                assertThat("Outer completion after the joined failure was caught",
                           outer.getMessage(), containsString("marked for rollback"));
            });

            verify(observedSource).getConnection();
            InOrder cleanup = inOrder(failingQuery, observed);
            cleanup.verify(failingQuery).setPoolable(false);
            cleanup.verify(failingQuery).setFetchSize(2);
            cleanup.verify(failingQuery).setQueryTimeout(4);
            cleanup.verify(failingQuery).close();
            cleanup.verify(observed).rollback();
            cleanup.verify(observed).close();
            verifyNoMoreInteractions(failingQuery);
            verify(observed, never()).commit();
        }
        assertThat("Committed row after the outer rollback", database.committedByName(inserted), is(Optional.empty()));
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    protected final void timesOutOnALockedRowAndRecovers() throws SQLException {
        Config source = manager.registry().get(Config.class).get("data.clients.jdbc.0.connection");
        String url = source.get("url").asString().get();
        String username = source.get("username").asString().get();
        String password = source.get("password").asString().get();
        try (Connection blocker = DriverManager.getConnection(url, username, password);
             Connection probe = DriverManager.getConnection(url, username, password);
             Statement lock = blocker.createStatement();
             PreparedStatement direct = probe.prepareStatement(TestSql.RENAME)) {
            blocker.setAutoCommit(false);
            try {
                assertThat(lock.executeUpdate("UPDATE CONTACT SET NAME = 'locked' WHERE ID = 1"), is(1));
                direct.setQueryTimeout(1);
                direct.setString(1, "probe-timeout");
                direct.setLong(2, 1);
                SQLException expected = assertThrows(SQLException.class, direct::executeUpdate);

                TxException failure = assertThrows(TxException.class, () -> Tx.transaction(Tx.Type.REQUIRED, () -> {
                    contacts.insertWithoutEmail("timeout-rollback");
                    return contacts.renameWithQueryTimeout(1, "application-timeout");
                }));
                assertThat(failure.getCause(), instanceOf(DataException.class));
                assertThat(failure.getCause().getCause(), instanceOf(SQLException.class));
                SQLException actual = (SQLException) failure.getCause().getCause();
                assertThat(actual.getSQLState(), is(expected.getSQLState()));
                assertThat(actual.getErrorCode(), is(expected.getErrorCode()));
            } finally {
                blocker.rollback();
            }
        }
        assertThat(contacts.findByName("alpha").orElseThrow().id(), is(1L));
        assertThat(database.committedByName("timeout-rollback"), is(Optional.empty()));
        assertThat(contacts.renameWithQueryTimeout(1, "timeout-recovered"), is(1L));
        assertThat(contacts.findByName("timeout-recovered").orElseThrow().id(), is(1L));
    }

    @AfterEach
    protected final void shutDownApplication() {
        if (manager != null) {
            manager.shutdown();
        }
    }

    private void withClient(JdbcClientConfig config, Consumer<ContactOperations> test) {
        Config applicationConfig = manager.registry().get(Config.class);
        manager.shutdown();
        TestConfigFactory.reset();
        try {
            manager = ServiceRegistryManager.start(ServiceRegistryConfig.builder()
                    .putContractInstance(JdbcClientConfig.class, config)
                    .build());
            test.accept(manager.registry().get(operationsType()));
        } finally {
            TestConfigFactory.config(applicationConfig);
        }
    }
}
