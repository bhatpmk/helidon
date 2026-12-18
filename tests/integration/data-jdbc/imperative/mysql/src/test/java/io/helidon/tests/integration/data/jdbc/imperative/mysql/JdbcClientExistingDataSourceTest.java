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
package io.helidon.tests.integration.data.jdbc.imperative.mysql;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import io.helidon.data.DataException;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.tests.integration.data.jdbc.database.mysql.MySqlTestDatabase;

import com.mysql.cj.jdbc.ServerPreparedStatement;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.sameInstance;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers(disabledWithoutDocker = true)
@ExtendWith(MySqlTestDatabase.class)
class JdbcClientExistingDataSourceTest {

    private static final AtomicLong DATABASE_SEQUENCE = new AtomicLong();
    private static final String CACHED_SQL = """
            SELECT N FROM (
                SELECT 1 AS N UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5
                UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9 UNION ALL SELECT 10
            ) SETTINGS_ROWS ORDER BY N
            """;
    private static final JdbcClient.RowMapper<Pokemon> POKEMON_MAPPER = row ->
            new Pokemon(row.get("ID", Integer.class), row.get("NAME", String.class));

    /**
     * Verifies standalone construction from an existing data source without
     * global registration, application ownership of the pool, and connection
     * return after successful and failed terminal operations.
     */
    @Test
    void executesThroughExistingDataSourceAndReturnsConnections() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(MySqlTestDatabase.jdbcUrl("jdbc_client_existing_" + DATABASE_SEQUENCE.incrementAndGet()));
        config.setUsername(MySqlTestDatabase.username());
        config.setPassword(MySqlTestDatabase.password());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(1_000);
        try (HikariDataSource dataSource = new HikariDataSource(config)) {
            JdbcClient client = JdbcClient.builder()
                    .dataSource(dataSource)
                    .build();

            assertThat(client.prototype().dataSource().orElseThrow(), sameInstance(dataSource));
            client.create("CREATE TABLE POKEMON (ID INT PRIMARY KEY, NAME VARCHAR(40) NOT NULL)")
                    .execute();
            assertPoolIdle(dataSource);
            assertThat(client.create("INSERT INTO POKEMON (ID, NAME) VALUES (?, ?)")
                               .bind(1, 25)
                               .bind(2, "Pikachu")
                               .execute(),
                       is(1L));
            assertPoolIdle(dataSource);
            assertThat(client.create("SELECT ID, NAME FROM POKEMON")
                               .map(POKEMON_MAPPER)
                               .list(),
                       is(List.of(new Pokemon(25, "Pikachu"))));
            assertPoolIdle(dataSource);

            assertThrows(DataException.class,
                         () -> client.create("SELECT MISSING_COLUMN FROM POKEMON")
                                 .map(String.class)
                                 .list());
            assertPoolIdle(dataSource);
            assertThat(client.create("SELECT COUNT(*) FROM POKEMON")
                               .map(Long.class)
                               .one(),
                       is(1L));
            assertPoolIdle(dataSource);
            assertThat(dataSource.isClosed(), is(false));
        }
    }

    @Test
    void keepsDriverStatementDefaultsAfterSuccessfulAndFailedOverrides() throws SQLException {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(MySqlTestDatabase.jdbcUrl("jdbc_settings_" + DATABASE_SEQUENCE.incrementAndGet())
                                  + "&useServerPrepStmts=true&useCursorFetch=true"
                                  + "&cachePrepStmts=true&prepStmtCacheSqlLimit=1024");
        config.setUsername(MySqlTestDatabase.username());
        config.setPassword(MySqlTestDatabase.password());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(1_000);
        try (HikariDataSource pool = new HikariDataSource(config)) {
            try (Connection connection = pool.getConnection()) {
                ServerPreparedStatement cached;
                try (PreparedStatement statement = connection.prepareStatement(CACHED_SQL)) {
                    cached = statement.unwrap(ServerPreparedStatement.class);
                }
                try (PreparedStatement statement = connection.prepareStatement(CACHED_SQL)) {
                    assertThat(statement.unwrap(ServerPreparedStatement.class), sameInstance(cached));
                }
            }
            JdbcClient client = JdbcClient.builder().dataSource(pool).build();
            long connectionId = client.create("SELECT CONNECTION_ID()").map(Long.class).one();
            assertCachedDefaults("Before applying settings", pool, connectionId);
            assertThat("Query with settings", client.create(CACHED_SQL).fetchSize(2).queryTimeout(Duration.ofSeconds(3))
                               .map(Integer.class).list(),
                       is(List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)));
            assertCachedDefaults("After successful execution with settings", pool, connectionId);

            int injectedErrorCode = 76321;
            DataSource failingSource = mock(DataSource.class);
            when(failingSource.getConnection()).thenAnswer(_ -> {
                Connection pooled = pool.getConnection();
                Connection connection = mock(Connection.class, delegatesTo(pooled));
                doAnswer(_ -> {
                    PreparedStatement statement = pooled.prepareStatement(CACHED_SQL);
                    PreparedStatement failing = mock(PreparedStatement.class, delegatesTo(statement));
                    doAnswer(_ -> {
                        assertThat("Fetch size before the timeout setter fails", statement.getFetchSize(), is(2));
                        throw new SQLException("The injected timeout setter failed.", "HY000", injectedErrorCode);
                    }).when(failing).setQueryTimeout(3);
                    return failing;
                }).when(connection).prepareStatement(CACHED_SQL);
                return connection;
            });
            JdbcClient failingClient = JdbcClient.builder().dataSource(failingSource).build();
            DataException failure = assertThrows(
                    DataException.class,
                    () -> failingClient.create(CACHED_SQL).fetchSize(2).queryTimeout(Duration.ofSeconds(3))
                            .map(Integer.class).list(),
                    "The second setter must fail");
            assertThat("Cause of the injected timeout failure", failure.getCause(), instanceOf(SQLException.class));
            SQLException cause = (SQLException) failure.getCause();
            assertThat("Vendor code from the injected timeout failure", cause.getErrorCode(), is(injectedErrorCode));
            assertCachedDefaults("After the injected timeout failure", pool, connectionId);
        }
    }

    private static void assertCachedDefaults(String phase, HikariDataSource source, long expectedConnectionId)
            throws SQLException {
        try (Connection connection = source.getConnection();
             PreparedStatement id = connection.prepareStatement("SELECT CONNECTION_ID()");
             PreparedStatement statement = connection.prepareStatement(CACHED_SQL);
             ResultSet rows = id.executeQuery()) {
            assertThat(phase + " query returned a connection ID", rows.next(), is(true));
            assertThat(phase + " physical connection ID", rows.getLong(1), is(expectedConnectionId));
            assertThat(phase + " fetch size", statement.getFetchSize(), is(0));
            assertThat(phase + " query timeout", statement.getQueryTimeout(), is(0));
            try (ResultSet reusedSql = statement.executeQuery()) {
                assertThat(phase + " query returned a row", reusedSql.next(), is(true));
                assertThat(phase + " first row", reusedSql.getInt(1), is(1));
            }
        }
    }

    private static void assertPoolIdle(HikariDataSource dataSource) {
        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections(), is(0));
    }

    private record Pokemon(int id, String name) {
    }
}
