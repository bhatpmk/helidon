<!--@frontmatter
description: "Configure JDBC fetch size and query timeout for clients and individual operations"
-->
# Fetch Size and Query Timeout

A per-query fetch size can reduce driver buffering for a large export without
changing small lookups on the same client. When the driver fetches incrementally,
smaller fetches can reduce its memory use and the risk of an out-of-memory error.
The query results returned by Data JDBC are still materialized in application memory.

`@Jdbc.FetchSize` supplies that hint for a repository query. `@Jdbc.QueryTimeout`
requests a statement execution timeout. Imperative applications use
`JdbcClient.Statement.fetchSize(int)` and `queryTimeout(Duration)` for the same
settings. Both programming models can also use settings configured on the client.

> [!IMPORTANT]
> Fetch size is a row-count hint, not a heap limit or a limit on returned rows.
> The driver can still buffer the full result, and individual rows can be large.
> Current query terminals materialize their results: `.list()` retains every
> mapped row, and a repository method returning `List` does the same. A fetch
> size alone cannot make these operations use bounded memory.

To keep each materialized result small, limit the rows in SQL and use
[deterministic paging](data-jdbc.md#database-portability).

## Declarative Usage

Place the annotations on repository methods. This repository gives an export
query its own fetch size and timeout while leaving a small lookup to use the
client settings:

```java [ContactRepository.java]
package example;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import io.helidon.common.Api;
import io.helidon.data.Data;
import io.helidon.data.jdbc.Jdbc;

@SuppressWarnings(Api.SUPPRESS_INCUBATING)
@Data.Repository
@Data.Provider("jdbc")
@Jdbc.Client("contacts")
public interface ContactRepository {

    @Jdbc.Statement("SELECT NAME FROM CONTACT WHERE ID = :id")
    Optional<String> findName(long id);

    @Jdbc.Statement("SELECT NAME FROM CONTACT ORDER BY ID")
    @Jdbc.FetchSize(100)
    @Jdbc.QueryTimeout(15)
    List<String> findNamesForExport();

    @Jdbc.Statement("UPDATE CONTACT SET NAME = :name WHERE ID = :id")
    @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
    @Jdbc.QueryTimeout(value = 2, unit = TimeUnit.MINUTES)
    long rename(String name, long id);
}
```

`findNamesForExport` requests a fetch size of 100 rows and a timeout of 15 seconds.
`rename` requests 120 seconds. Neither method changes the settings used by
`findName` or by another invocation on the client.

The annotations also apply to methods that load
[SQL from configuration](configured-statements.md). Inherited timeout declarations
are compared in seconds, so 60 seconds and one minute are equivalent. An absent
annotation and explicit zero remain different contracts.

## Imperative Usage

Given a `JdbcClient jdbcClient`, supply overrides before selecting a result
mapping or executing the statement:

```java
import java.time.Duration;
import java.util.List;

List<String> names = jdbcClient.create("SELECT NAME FROM CONTACT ORDER BY ID")
        .fetchSize(100)
        .queryTimeout(Duration.ofSeconds(15))
        .map(String.class)
        .list();

long updated = jdbcClient.create("UPDATE CONTACT SET NAME = ? WHERE ID = ?")
        .queryTimeout(Duration.ofMinutes(2))
        .bind(1, "Ada")
        .bind(2, 123L)
        .execute();
```

The first operation requests the same settings as the annotated export query.
The update uses only the timeout. Each statement is single use, and its overrides
do not change the client. Overrides also work on a statement obtained from a
[`prepare(...)` supplier](configured-statements.md#imperative-applications).

For an update that returns generated keys, set the timeout before calling
`generatedKeys()`. Fetch size applies to ordinary queries, so it cannot be set
explicitly on an update or generated key operation.

## Client Configuration and Precedence

Configure settings on a client when several operations should share them.
Client settings also apply when a repository method omits both setting annotations.
Every applicable operation requests the [statement cache opt-out](#statement-caches).
This can add preparation overhead for frequent, small queries.

This example uses an already registered `contacts-datasource`:

```yaml [application.yaml]
data:
  clients:
    jdbc:
      - name: "contacts"
        data-source: "contacts-datasource"
        properties:
          jdbc:
            statement:
              fetch-size: 200
              query-timeout: "PT30S"
```

The annotation uses a number and a `TimeUnit`. Configuration uses an ISO 8601
duration parsed into `java.time.Duration`. These examples all mean 30 seconds:

| Location | Timeout representation |
|----------|------------------------|
| Repository annotation | `@Jdbc.QueryTimeout(30)` or `@Jdbc.QueryTimeout(value = 30, unit = TimeUnit.SECONDS)` |
| Imperative API or client builder argument | `Duration.ofSeconds(30)` |
| YAML configuration | `query-timeout: "PT30S"` |

The builder exposes the same two settings, using an integer fetch size and a
`Duration`:

```java
import java.time.Duration;

import io.helidon.data.jdbc.JdbcClient;

JdbcClient jdbcClient = JdbcClient.builder()
        .dataSource(contactsDataSource)
        .statementFetchSize(200)
        .statementQueryTimeout(Duration.ofSeconds(30))
        .build();
```

The application retains ownership of `contactsDataSource`. This
[standalone client](imperative.md#standalone-clients) obtains and closes a
connection for each operation and does not join managed local transactions.

Helidon resolves each applicable setting independently:

1. Use the method annotation or imperative statement override when present.
2. Otherwise, use the explicitly configured client value.
3. If both omit the setting, leave the JDBC driver value unchanged.

Helidon supplies neither value by default. With the client settings above, queries
resolve their settings as follows:

| Query override | Fetch size | Query timeout |
|----------------|------------|---------------|
| None, as in `findName` | 200 rows. | 30 seconds. |
| Only `@Jdbc.FetchSize(100)` or `.fetchSize(100)` | 100 rows. | 30 seconds. |
| Only `@Jdbc.QueryTimeout(0)` or `.queryTimeout(Duration.ZERO)` | 200 rows. | Zero, requesting no JDBC query timeout. |

Zero is an explicit value. Fetch size zero tells the driver to ignore the fetch
size hint, while timeout zero requests no JDBC query timeout. Either zero
overrides a positive client setting and still triggers the
[statement cache opt-out](#statement-caches).

## Accepted Values and Operation Scope

Fetch size accepts integers from zero through `Integer.MAX_VALUE`.

`@Jdbc.QueryTimeout` requires a `long value()` and has an optional
`TimeUnit unit()` that defaults to `TimeUnit.SECONDS`. Every
[`TimeUnit` constant](https://docs.oracle.com/en/java/javase/27/docs/api/java.base/java/util/concurrent/TimeUnit.html)
is accepted. A day is exactly 24 hours. Generation converts the nonnegative value
exactly to whole seconds, then checks that the result is at most
`Integer.MAX_VALUE`:

| Annotation | Result |
|------------|--------|
| `@Jdbc.QueryTimeout(value = 1000, unit = TimeUnit.MILLISECONDS)` | One second. |
| `@Jdbc.QueryTimeout(value = 3_000_000_000L, unit = TimeUnit.MILLISECONDS)` | 3,000,000 seconds. The raw value may exceed the integer range. |
| `@Jdbc.QueryTimeout(value = 1500, unit = TimeUnit.MILLISECONDS)` | Compilation fails because the value contains fractional seconds. |

Negative values, fractional seconds, conversion overflow, and converted seconds
above the JDBC integer range fail generation. Helidon does not round, truncate,
or saturate the value. Zero is valid in every unit.

Client and imperative timeouts use the same whole-second range. Client settings
are validated during construction, and imperative overrides are validated when
supplied. A null `Duration` is rejected with `NullPointerException`.

Driver limits can be smaller than the JDBC range. Connector/J 26.7.0 was observed
to overflow at 2,147,484 seconds.

| Operation | Fetch size | Query timeout |
|-----------|------------|---------------|
| Ordinary query | Applies. | Applies. |
| Ordinary update | A client value is skipped. An explicit override is rejected. | Applies. |
| Update returning generated keys | A client value is skipped. An explicit override is rejected. | Applies to the statement that executes the update. |

Invalid fetch-size annotations on updates fail generation. Imperative updates
with an explicit fetch size fail before acquiring a connection. Query timeout
covers JDBC statement execution. The driver determines whether it also covers
later result reads. It does not set a connection acquisition timeout, an
application processing deadline, or a transaction timeout. See the
[JDBC query timeout contract](https://docs.oracle.com/en/java/javase/27/docs/api/java.sql/java/sql/Statement.html#setQueryTimeout(int)).

If migrating from the earlier annotation, replace `@Jdbc.QueryTimeout(seconds = 15)`
with `@Jdbc.QueryTimeout(15)`, or use the named `value` member. Recompile separately
compiled repository parent interfaces that use the earlier member.

## Driver Requirements for Incremental Fetching

Setting fetch size does not enable incremental fetching for every driver. Check
the driver configuration as well as the requested row count:

| Driver | Conditions and behavior |
|--------|-------------------------|
| PostgreSQL JDBC | Cursor fetching needs a positive fetch size, auto-commit disabled, a forward-only result set, and a single SQL statement. Data JDBC uses forward-only results and one statement per operation. Use a managed client in a [local JDBC transaction](data-jdbc.md#local-transactions) to disable auto-commit. See [pgJDBC cursor fetching](https://jdbc.postgresql.org/documentation/query/#getting-results-based-on-a-cursor). |
| MySQL Connector/J | Cursor fetching needs `useCursorFetch=true` in the connection configuration and a positive fetch size. Helidon does not enable that driver property automatically. See [Connector/J implementation notes](https://dev.mysql.com/doc/connector-j/en/connector-j-reference-implementation-notes.html). |
| Oracle JDBC | Fetch size controls row prefetching. Larger fetches can reduce database round trips while increasing memory use. Tune the value for the row size and workload. See [Oracle JDBC performance extensions](https://docs.oracle.com/en/database/oracle/oracle-database/26/jjdbc/performance-extensions.html). |

These conditions affect driver buffering. They do not change result materialization
or cardinality checks in Data JDBC. The
[JDBC fetch size contract](https://docs.oracle.com/en/java/javase/27/docs/api/java.sql/java/sql/Statement.html#setFetchSize(int))
defines the value as a hint. Managed Streaming integration, stored procedure
timeouts, and batch timeouts are separate follow-ups.

## Statement Caches

Helidon requests cache exclusion to prevent one operation's fetch size or timeout
from carrying into a later execution. A driver or pool can retain a prepared
statement when it is closed and reuse it for the same SQL, even though each
Helidon statement is single use.

When either applicable setting is present, including explicit zero, Helidon calls
`Statement.setPoolable(false)` after preparation and before applying either
setting. Settings are applied before parameter binding and execution. Helidon
does not restore `poolable` to `true` before closing the statement. A cache that
honors the hint discards that instance on close.

Marking the statement first also covers partial setup failures. For example, the
fetch size setter can succeed before the timeout setter fails. The statement then
closes with its modified fetch size and the poolable flag still false. A failure
while applying settings prevents binding and execution and follows the existing
cleanup and [transaction rules](data-jdbc.md#local-transactions).

A later execution of the same SQL may need a fresh prepare, including statement
allocation and driver or database preparation work. This can increase latency or
reduce throughput for frequent, short queries. Helidon requests the same cache
exclusion even when a driver or pool would reset the settings correctly on reuse.

`setPoolable(false)` is itself a hint. If the driver or pool ignores it and
carries settings into later executions, disable statement caching for clients
that use these settings. See the
[JDBC statement poolability contract](https://docs.oracle.com/en/java/javase/27/docs/api/java.sql/java/sql/Statement.html#setPoolable(boolean)).

When neither setting applies, Helidon skips `setPoolable`, `setFetchSize`, and
`setQueryTimeout`.

Connection pooling continues normally. The Helidon
[parameter count cache](data-jdbc.md#parameter-count-cache) stores SQL parameter
counts and operates independently of statement caching.
