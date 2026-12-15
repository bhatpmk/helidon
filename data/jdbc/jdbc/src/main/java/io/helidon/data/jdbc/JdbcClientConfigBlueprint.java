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
package io.helidon.data.jdbc;

import java.time.Duration;
import java.util.Optional;

import io.helidon.builder.api.Option;
import io.helidon.builder.api.Prototype;
import io.helidon.common.Api;
import io.helidon.data.sql.common.SqlConfig;
import io.helidon.service.registry.Service;

/**
 * Configuration for a JDBC client.
 * <p>
 * A client can use an existing data source owned by the application, a named
 * data source, or direct connection settings. An existing data source can be
 * supplied only through a programmatic builder. Registry managed clients are
 * configured under {@code data.clients.jdbc}.
 * <p>
 * A configured statement fetch size or query timeout is used unless the application supplies an override
 * for that setting. For operations that use either setting, Helidon asks the driver to skip statement caching.
 * A later execution of the same SQL may require a fresh prepare. Disable the statement cache for clients that
 * use these settings if their driver or pool ignores the hint and carries settings over.
 */
@Api.Incubating
@Api.Since("27.0.0")
@Prototype.Blueprint(createEmptyPublic = false, decorator = JdbcClientConfigSupport.Decorator.class)
@Prototype.Configured(JdbcClientConfigFactory.CONFIG_KEY)
@Prototype.IncludeDefaultMethods({"statementFetchSize", "statementQueryTimeout"})
interface JdbcClientConfigBlueprint extends SqlConfig, Prototype.Factory<JdbcClient> {

    /**
     * Logical name of this client.
     *
     * @return client name
     */
    @Option.Configured
    @Option.Default(Service.Named.DEFAULT_NAME)
    String name();

    /**
     * The maximum number of SQL marker counts retained by this client must be between zero and 4096 inclusive,
     * where zero disables retention while marker validation continues.
     * This value is owned by Helidon Data JDBC and is not passed to JDBC.
     *
     * @return parameter count cache capacity
     */
    @Option.Configured("properties.jdbc.parameter-count-cache.capacity")
    @Option.DefaultInt(256)
    int parameterCountCacheCapacity();

    /**
     * The maximum SQL string length admitted to the parameter count cache must be a positive number of UTF-16 code
     * units and its product with the cache capacity must not exceed 16,777,216 code units, but SQL longer than this
     * value remains executable and is scanned without being retained.
     * This value is owned by Helidon Data JDBC and is not passed to JDBC.
     *
     * @return maximum cacheable SQL length
     */
    @Option.Configured("properties.jdbc.parameter-count-cache.max-sql-length")
    @Option.DefaultInt(4096)
    int parameterCountCacheMaxSqlLength();

    /**
     * When an ordinary query uses this fetch size, including zero, Helidon calls {@code setPoolable(false)} before
     * applying it, so later executions may require a fresh prepare and clients must disable statement caching if the
     * driver or pool ignores the hint and carries settings over.
     * An absent value leaves the driver setting in place. Zero tells the driver to ignore the fetch size hint.
     *
     * @return optional query fetch size
     */
    @Option.Configured("properties.jdbc.statement.fetch-size")
    default Optional<Integer> statementFetchSize() {
        return Optional.empty();
    }

    /**
     * When a JDBC statement uses this query timeout, including zero, Helidon calls {@code setPoolable(false)} before
     * applying it, so later executions may require a fresh prepare and clients must disable statement caching if the
     * driver or pool ignores the hint and carries settings over.
     * An absent value leaves the driver setting in place.
     * Use an ISO 8601 duration in configuration, such as {@code PT30S}. The duration must be nonnegative and
     * contain whole seconds up to {@link Integer#MAX_VALUE}. Zero requests no query timeout. Drivers can support
     * a smaller effective range. MySQL Connector/J 26.7.0 can overflow for values above 2,147,483 seconds.
     * <p>
     * The {@code statementQueryTimeout(Duration)} builder method throws {@link NullPointerException} if the
     * supplied timeout is {@code null}.
     *
     * @return optional statement execution timeout
     */
    @Option.Configured("properties.jdbc.statement.query-timeout")
    default Optional<Duration> statementQueryTimeout() {
        return Optional.empty();
    }
}
