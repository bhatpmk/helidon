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
package io.helidon.data.jdbc.codegen;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import javax.sql.DataSource;

import io.helidon.builder.api.RuntimeType;
import io.helidon.codegen.apt.AptProcessor;
import io.helidon.codegen.testing.TestCompiler;
import io.helidon.common.Generated;
import io.helidon.common.mapper.OptionalValue;
import io.helidon.common.types.TypeName;
import io.helidon.config.Config;
import io.helidon.data.Data;
import io.helidon.data.codegen.DataGeneratorProvider;
import io.helidon.data.codegen.common.RepositoryCodegenProvider;
import io.helidon.data.jdbc.JdbcClient;
import io.helidon.service.registry.Service;
import io.helidon.transaction.Tx;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.stringContainsInOrder;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class JdbcPrecompiledParentGenerationTest {
    private static final String TIMEOUT_HOLDER_NAME = "TimeoutRepository__JdbcTimeouts";

    /**
     * Proves JDBC generation retains the complete contracts of inherited
     * abstract methods declared by a separately compiled parent interface and
     * resolves a generic record result using the child's concrete type argument.
     *
     * @throws IOException when generated source cannot be inspected
     */
    @Test
    void generatesInheritedMethodsFromPrecompiledParent() throws IOException {
        TestCompiler.Result parent = TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addClasspath(List.of(Config.class, OptionalValue.class, RuntimeType.class,
                                      JdbcClient.class))
                .addSource("PrecompiledRepositoryContract.java", """
                        package example;

                        import io.helidon.data.jdbc.Jdbc;

                        public interface PrecompiledRepositoryContract<T> {
                            int Duration = 1;
                            int java = 2;

                            @Jdbc.Statement("SELECT COUNT(*) FROM TEST_VALUE")
                            @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                            @Jdbc.FetchSize(0)
                            @Jdbc.QueryTimeout(6)
                            int count();

                            @Jdbc.Statement("INSERT INTO TEST_VALUE (VALUE) VALUES (?)")
                            @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
                            @Jdbc.GeneratedKeys("ID")
                            @Jdbc.RowMapper(KeyMapper.class)
                            Key insert(String value);

                            @Jdbc.Statement("SELECT VALUE FROM TEST_VALUE")
                            Projection<T> projection();
                        }
                        """)
                .addSource("Key.java", """
                        package example;

                        public record Key(long id) {
                        }
                        """)
                .addSource("Projection.java", """
                        package example;

                        public record Projection<T>(T value) {
                        }
                        """)
                .addSource("KeyMapper.java", """
                        package example;

                        import io.helidon.data.jdbc.JdbcClient;

                        public final class KeyMapper implements JdbcClient.RowMapper<Key> {
                            @Override
                            public Key map(JdbcClient.Row row) {
                                return new Key(row.get(1, Long.class));
                            }
                        }
                        """)
                .build()
                .compile();

        String parentDiagnostics = String.join("\n", parent.diagnostics());
        assertThat(parentDiagnostics, parent.success(), is(true));

        TestCompiler.Result child = TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addProcessor(AptProcessor::new)
                .addClasspath(List.of(Config.class, OptionalValue.class, RuntimeType.class,
                                      Data.class,
                                      JdbcClient.class,
                                      Service.class,
                                      Tx.class,
                                      Generated.class,
                                      TypeName.class,
                                      DataGeneratorProvider.class,
                                      RepositoryCodegenProvider.class,
                                      JdbcRepositoryGeneratorProvider.class))
                .addClasspathEntry(parent.classOutput())
                .addSource("PrecompiledParentRepository.java", """
                        package example;

                        import io.helidon.data.Data;

                        @Data.Repository
                        @Data.Provider("jdbc")
                        public interface PrecompiledParentRepository extends PrecompiledRepositoryContract<String> {
                        }
                        """)
                .build()
                .compile();

        String childDiagnostics = String.join("\n", child.diagnostics());
        assertThat(childDiagnostics, child.success(), is(true));

        Path generatedSource = child.sourceOutput().resolve("example/PrecompiledParentRepository__Jdbc.java");
        Path generatedClass = child.classOutput().resolve("example/PrecompiledParentRepository__Jdbc.class");
        assertThat(Files.exists(generatedSource), is(true));
        assertThat(Files.exists(generatedClass), is(true));
        String source = Files.readString(generatedSource);
        assertThat(source, containsString("KeyMapper keyMapper"));
        assertThat(source, containsString(".map(int.class).one()"));
        assertThat(source, stringContainsInOrder(".fetchSize(0);",
                                                 ".queryTimeout(QUERY_TIMEOUTS.QUERY_TIMEOUT_6);",
                                                 ".map(int.class).one()"));
        assertThat(source, containsString(".generatedKeys().addColumn(\"ID\").map(keyMapper).one()"));
        assertThat(source, containsString("JdbcClient.RowMapper<Projection<String>>"));
        assertThat(source, containsString("new Projection<String>(row.get(\"value\", String.class))"));
    }

    /**
     * Proves JDBC generation resolves the entity type supplied by a repository
     * that specializes a separately compiled generic parent interface.
     */
    @Test
    void resolvesEntityTypeFromPrecompiledGenericParent() {
        TestCompiler.Result parent = TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addClasspath(List.of(Data.class))
                .addSource("PrecompiledGenericRepository.java", """
                        package example;

                        import io.helidon.data.Data;

                        public interface PrecompiledGenericRepository<E>
                                extends Data.GenericRepository<E, Long> {
                        }
                        """)
                .build()
                .compile();

        String parentDiagnostics = String.join("\n", parent.diagnostics());
        assertThat(parentDiagnostics, parent.success(), is(true));

        TestCompiler.Result child = TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addProcessor(AptProcessor::new)
                .addClasspath(List.of(Config.class, OptionalValue.class, RuntimeType.class,
                                      Data.class,
                                      JdbcClient.class,
                                      Service.class,
                                      Tx.class,
                                      Generated.class,
                                      TypeName.class,
                                      DataGeneratorProvider.class,
                                      RepositoryCodegenProvider.class,
                                      JdbcRepositoryGeneratorProvider.class))
                .addClasspathEntry(parent.classOutput())
                .addSource("Books.java", """
                        package example;

                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;

                        record Book(long id, String name) {
                        }

                        @Data.Repository
                        @Data.Provider("jdbc")
                        interface Books extends PrecompiledGenericRepository<Book> {
                            @Jdbc.Statement("SELECT NAME FROM BOOK")
                            String name();
                        }
                        """)
                .build()
                .compile();

        String childDiagnostics = String.join("\n", child.diagnostics());
        assertThat(childDiagnostics, child.success(), is(true));
        assertThat(Files.exists(child.sourceOutput().resolve("example/Books__Jdbc.java")), is(true));
    }

    @Test
    void validatesStatementSettingsAndCompilesAConfiguredOverrideWithANameCollision() throws IOException {
        TestCompiler.Result configured = compile("Configured.java", """
                package example;
                import java.util.concurrent.TimeUnit;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface SettingsParent {
                    int Duration = 1;
                    int java = 2;
                    int Configured__JdbcTimeouts = 3;
                }
                @Data.Repository @Data.Provider("jdbc")
                interface Configured extends SettingsParent {
                    @Jdbc.Statement("${settings.find}")
                    @Jdbc.FetchSize(4)
                    @Jdbc.QueryTimeout(value = 6000, unit = TimeUnit.MILLISECONDS)
                    <Duration> String find(String QUERY_TIMEOUTS);
                }
                """);
        assertThat(String.join("\n", configured.diagnostics()), configured.success(), is(true));
        String generated = Files.readString(configured.sourceOutput().resolve("example/Configured__Jdbc.java"));
        assertThat(generated,
                   stringContainsInOrder(".fetchSize(4);", ".queryTimeout(QUERY_TIMEOUTS.QUERY_TIMEOUT_6);", ".bind("));

        for (String annotation : List.of("@Jdbc.FetchSize(-1)", "@Jdbc.QueryTimeout(-1)", "@Jdbc.FetchSize(0)")) {
            TestCompiler.Result invalid = compile("InvalidSettings.java", """
                    package example;
                    import io.helidon.data.Data;
                    import io.helidon.data.jdbc.Jdbc;
                    @Data.Repository @Data.Provider("jdbc")
                    interface InvalidSettings {
                        @Jdbc.Statement("UPDATE TEST_VALUE SET VALUE = 1")
                        @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
                        %s
                        int update();
                    }
                    """.formatted(annotation));
            String diagnostics = String.join("\n", invalid.diagnostics());
            assertThat(annotation + System.lineSeparator() + diagnostics, invalid.success(), is(false));
            assertThat(annotation, diagnostics, containsString(annotation.endsWith("(0)")
                                                                       ? "@Jdbc.FetchSize requires an ordinary query."
                                                                       : "must be nonnegative."));
        }
    }

    @Test
    void normalizesTimeoutUnits() throws IOException, ReflectiveOperationException, SQLException {
        List<Map.Entry<String, Integer>> cases = List.of(
                Map.entry("@Jdbc.QueryTimeout(15)", 15),
                Map.entry("@Jdbc.QueryTimeout(value = 15, unit = TimeUnit.SECONDS)", 15),
                Map.entry("@Jdbc.QueryTimeout(value = 2, unit = TimeUnit.MINUTES)", 120),
                Map.entry("@Jdbc.QueryTimeout(value = 1, unit = TimeUnit.HOURS)", 3600),
                Map.entry("@Jdbc.QueryTimeout(value = 1, unit = TimeUnit.DAYS)", 86400),
                Map.entry("@Jdbc.QueryTimeout(value = 1000, unit = TimeUnit.MILLISECONDS)", 1),
                Map.entry("@Jdbc.QueryTimeout(value = 1_000_000, unit = TimeUnit.MICROSECONDS)", 1),
                Map.entry("@Jdbc.QueryTimeout(value = 15_000_000_000L, unit = TimeUnit.NANOSECONDS)", 15),
                Map.entry("@Jdbc.QueryTimeout(value = 3_000_000_000L, unit = TimeUnit.MILLISECONDS)", 3_000_000),
                Map.entry("@Jdbc.QueryTimeout(Integer.MAX_VALUE)", Integer.MAX_VALUE),
                Map.entry("@Jdbc.QueryTimeout(value = Integer.MAX_VALUE * 1000L, unit = TimeUnit.MILLISECONDS)",
                          Integer.MAX_VALUE));
        for (var testCase : cases) {
            String annotation = testCase.getKey();
            TestCompiler.Result result = timeoutRepositoryCompiler(annotation)
                    .addSource("TimeoutParent.java", "package example; interface TimeoutParent {}")
                    .build().compile();
            assertAnnotatedTimeout(annotation, result, testCase.getValue());
        }
        for (TimeUnit unit : TimeUnit.values()) {
            String annotation = "@Jdbc.QueryTimeout(value = 0, unit = TimeUnit." + unit + ")";
            TestCompiler.Result result = timeoutRepositoryCompiler(annotation)
                    .addSource("TimeoutParent.java", "package example; interface TimeoutParent {}")
                    .build().compile();
            assertAnnotatedTimeout(annotation, result, 0);
        }
    }

    @Test
    void rejectsInvalidTimeoutUnits() {
        List<Map.Entry<String, String>> cases = List.of(
                Map.entry("@Jdbc.QueryTimeout", "value"),
                Map.entry("@Jdbc.QueryTimeout(value = 500, unit = TimeUnit.MILLISECONDS)", "exactly to whole seconds"),
                Map.entry("@Jdbc.QueryTimeout(value = 1500, unit = TimeUnit.MILLISECONDS)", "exactly to whole seconds"),
                Map.entry("@Jdbc.QueryTimeout(value = 1, unit = TimeUnit.MICROSECONDS)", "exactly to whole seconds"),
                Map.entry("@Jdbc.QueryTimeout(value = 1, unit = TimeUnit.NANOSECONDS)", "exactly to whole seconds"),
                Map.entry("@Jdbc.QueryTimeout(Integer.MAX_VALUE + 1L)", "at most 2147483647 seconds"),
                Map.entry("@Jdbc.QueryTimeout(value = Long.MAX_VALUE, unit = TimeUnit.DAYS)", "at most 2147483647 seconds"));
        for (var testCase : cases) {
            String annotation = testCase.getKey();
            TestCompiler.Result result = timeoutRepositoryCompiler(annotation)
                    .addSource("TimeoutParent.java", "package example; interface TimeoutParent {}")
                    .build().compile();
            String diagnostics = String.join("\n", result.diagnostics());
            assertThat(annotation + "\n" + diagnostics, result.success(), is(false));
            assertThat(annotation, diagnostics, containsString(testCase.getValue()));
        }
        for (TimeUnit unit : TimeUnit.values()) {
            for (String value : List.of("-1", "Long.MIN_VALUE")) {
                String annotation = "@Jdbc.QueryTimeout(value = " + value + ", unit = TimeUnit." + unit + ")";
                TestCompiler.Result result = timeoutRepositoryCompiler(annotation)
                        .addSource("TimeoutParent.java", "package example; interface TimeoutParent {}")
                        .build().compile();
                String diagnostics = String.join("\n", result.diagnostics());
                assertThat(annotation + "\n" + diagnostics, result.success(), is(false));
                assertThat(annotation, diagnostics, containsString("must be nonnegative"));
            }
        }
    }

    @Test
    void comparesNormalizedInheritedTimeouts() throws IOException, ReflectiveOperationException, SQLException {
        record InheritedTimeout(String left, String right, int seconds) {
        }
        List<InheritedTimeout> cases = List.of(
                new InheritedTimeout("@Jdbc.QueryTimeout(60)",
                                     "@Jdbc.QueryTimeout(value = 60, unit = TimeUnit.SECONDS)", 60),
                new InheritedTimeout("@Jdbc.QueryTimeout(60)",
                                     "@Jdbc.QueryTimeout(value = 1, unit = TimeUnit.MINUTES)", 60),
                new InheritedTimeout("@Jdbc.QueryTimeout(0)",
                                     "@Jdbc.QueryTimeout(value = 0, unit = TimeUnit.NANOSECONDS)", 0),
                new InheritedTimeout("@Jdbc.QueryTimeout(60)",
                                     "@Jdbc.QueryTimeout(value = 2, unit = TimeUnit.MINUTES)", -1),
                new InheritedTimeout("@Jdbc.QueryTimeout(0)", "", -1));
        for (boolean precompiled : List.of(false, true)) {
            for (boolean configured : List.of(false, true)) {
                for (InheritedTimeout testCase : cases) {
                    String description = "Precompiled=" + precompiled + ", configured=" + configured + ": " + testCase;
                    String sql = configured
                            ? "${settings.find:SELECT VALUE FROM TEST_VALUE}"
                            : "SELECT VALUE FROM TEST_VALUE";
                    String parents = """
                            package example;
                            import java.util.concurrent.TimeUnit;
                            import io.helidon.data.jdbc.Jdbc;
                            interface Left {
                                @Jdbc.Statement("%s") %s
                                String find();
                            }
                            interface Right {
                                @Jdbc.Statement("%s") %s
                                String find();
                            }
                            """.formatted(sql, testCase.left(), sql, testCase.right());
                    TestCompiler.Builder compiler = compiler().addSource("TimeoutProbe.java", """
                            package example;
                            import java.util.function.Supplier;
                            import io.helidon.config.Config;
                            import io.helidon.data.Data;
                            import io.helidon.data.jdbc.JdbcClient;
                            public record TimeoutProbe(JdbcClient client) implements Supplier<String> {
                                public String get() {
                                    return new TimeoutRepository__Jdbc(client%s).find();
                                }
                            }
                            @Data.Repository @Data.Provider("jdbc")
                            interface TimeoutRepository extends Left, Right {}
                            """.formatted(configured ? ", Config.empty()" : ""));
                    Path[] dependencies;
                    if (precompiled) {
                        TestCompiler.Result parent = TestCompiler.builder().currentRelease().printDiagnostics(false)
                                .addClasspath(List.of(JdbcClient.class, Config.class, OptionalValue.class, RuntimeType.class))
                                .addSource("Parents.java", parents).build().compile();
                        assertThat(description + "\n" + String.join("\n", parent.diagnostics()), parent.success(), is(true));
                        compiler.addClasspathEntry(parent.classOutput());
                        dependencies = new Path[] {parent.classOutput()};
                    } else {
                        compiler.addSource("Parents.java", parents);
                        dependencies = new Path[0];
                    }
                    TestCompiler.Result result = compiler.build().compile();
                    if (testCase.seconds() < 0) {
                        String diagnostics = String.join("\n", result.diagnostics());
                        assertThat(description + "\n" + diagnostics, result.success(), is(false));
                        assertThat(description, diagnostics, containsString("conflicting JDBC"));
                    } else {
                        assertAnnotatedTimeout(description, result, testCase.seconds(), dependencies);
                    }
                }
            }
        }
    }

    @Test
    void usesAnnotatedTimeoutWhenThePackageAlreadyContainsTheHolderName()
            throws IOException, ReflectiveOperationException, SQLException {
        TestCompiler.Result result = timeoutRepositoryCompiler(1)
                .addSource("TimeoutParent.java", """
                        package example;

                        interface TimeoutParent {
                        }

                        class TimeoutRepository__JdbcTimeouts {
                        }
                        """)
                .build()
                .compile();

        assertAnnotatedTimeout(result, 1);
    }

    @Test
    void usesAnnotatedTimeoutWhenAPrecompiledParentDeclaresTheHolderName()
            throws IOException, ReflectiveOperationException, SQLException {
        TestCompiler.Result parent = TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addSource("TimeoutParent.java", """
                        package example;

                        import java.time.Duration;

                        public interface TimeoutParent extends TimeoutAncestor {
                        }

                        interface TimeoutAncestor {
                            class TimeoutRepository__JdbcTimeouts {
                                final Duration QUERY_TIMEOUT_1 = Duration.ofSeconds(99);
                            }
                        }

                        class TimeoutRepository__JdbcTimeouts2 {
                        }
                        """)
                .build()
                .compile();
        assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));

        TestCompiler.Result result = timeoutRepositoryCompiler(1)
                .addClasspathEntry(parent.classOutput())
                .build()
                .compile();
        assertAnnotatedTimeout(result, 1, parent.classOutput());
        assertThat("Generated output redefines the precompiled package type",
                   Files.exists(result.classOutput().resolve("example/TimeoutRepository__JdbcTimeouts2.class")),
                   is(false));
    }

    @Test
    void reusesTimeoutHolderAcrossIncrementalCompilations(@TempDir Path workDir)
            throws IOException, ReflectiveOperationException, SQLException {
        assertStableTimeoutHolder(workDir, "", List.of(), List.of(TIMEOUT_HOLDER_NAME + ".class"));
    }

    @Test
    void reusesFallbackHolderWhileReservingApplicationTypes(@TempDir Path workDir)
            throws IOException, ReflectiveOperationException, SQLException {
        TestCompiler.Result dependency = TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addClasspath(List.of(Generated.class))
                .addSource("TimeoutRepository__JdbcTimeouts.java", """
                        package example;

                        import io.helidon.common.Generated;

                        @Generated(value = "io.helidon.data.jdbc.codegen.JdbcRepositoryGenerator",
                                   trigger = "example.TimeoutRepository", comments = "JDBC query timeout holder.")
                        class TimeoutRepository__JdbcTimeouts {
                        }
                        """)
                .build()
                .compile();
        assertThat(String.join("\n", dependency.diagnostics()), dependency.success(), is(true));

        assertStableTimeoutHolder(workDir, """
                @Generated(value = "io.helidon.data.jdbc.codegen.JdbcRepositoryGenerator",
                           trigger = "example.TimeoutRepository", comments = "JDBC query timeout holder.")
                class TimeoutRepository__JdbcTimeouts2 {
                }
                """,
                                  List.of(dependency.classOutput()),
                                  List.of(TIMEOUT_HOLDER_NAME + "2.class", TIMEOUT_HOLDER_NAME + "3.class"));
    }

    @Test
    void rejectsConflictingInheritedSettingsIncludingAbsentVersusZero() {
        TestCompiler.Result conflict = compile("Child.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface Left {
                    @Jdbc.Statement("SELECT VALUE FROM TEST_VALUE") @Jdbc.QueryTimeout(0)
                    String find();
                }
                interface Right {
                    @Jdbc.Statement("SELECT VALUE FROM TEST_VALUE")
                    String find();
                }
                @Data.Repository @Data.Provider("jdbc")
                interface Child extends Left, Right {
                }
                """);
        String diagnostics = String.join("\n", conflict.diagnostics());
        assertThat(diagnostics, conflict.success(), is(false));
        assertThat(diagnostics, containsString("conflicting JDBC"));
    }

    @Test
    void resolvesConfiguredContractsFromSeparatelyCompiledParents() {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.count}") @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                    int count();
                    @Jdbc.Statement("${application.sql.projection}")
                    T projection(String name);
                }
                """, true, "extends Parent<String> {}");
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    @Test
    void rejectsConflictingInheritedLogicalInputNames() {
        TestCompiler.Result result = compile("Child.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                interface Left {
                    @Jdbc.Statement("${application.sql.find}") String find(String left);
                }
                interface Right {
                    @Jdbc.Statement("${application.sql.find}") String find(String right);
                }
                @Data.Repository @Data.Provider("jdbc")
                interface Child extends Left, Right {
                }
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(false));
        assertThat(String.join("\n", result.diagnostics()), containsString("incompatible parameter names"));
    }

    /**
     * A compiler placeholder cannot establish the deployment marker contract.
     */
    @Test
    void rejectsConfiguredInputsFromParentsWithoutParameterNames() {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.projection}")
                    T projection(String name);
                }
                """, false, "extends Parent<String> {}");
        String diagnostics = String.join("\n", result.diagnostics());
        assertThat(diagnostics, result.success(), is(false));
        assertThat(diagnostics, containsString("parameter 1"));
        assertThat(diagnostics, containsString("projection"));
        assertThat(diagnostics, containsString("-parameters"));
        assertThat(diagnostics, containsString("redeclare"));
    }

    /**
     * Erased declaration descriptors distinguish generic and overloaded compiled methods.
     */
    @Test
    void resolvesRetainedNamesAcrossGenericAndOverloadedDeclarations() {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.generic}")
                    T find(T name);
                    @Jdbc.Statement("${application.sql.binary}")
                    String find(byte[] bytes);
                    @Jdbc.Statement("${application.sql.primitive}")
                    String find(boolean enabled, byte tiny, short small, int count, long id, float ratio, double value);
                    @Jdbc.Statement("${application.sql.rename}")
                    void rename(String name);
                    @Jdbc.Statement("${application.sql.count}") @Jdbc.Execution(Jdbc.ExecutionType.QUERY)
                    int count(long id);
                }
                """, true, "extends Parent<String> {}");
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * The spelling arg0 is valid when it comes from source or retained metadata.
     */
    @Test
    void acceptsDeclaredArg0NamesInSourceAndCompiledParents() {
        TestCompiler.Result inherited = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.find}")
                    String find(String arg0);
                }
                """, true, "extends Parent<String> {}");
        assertThat(String.join("\n", inherited.diagnostics()), inherited.success(), is(true));
        TestCompiler.Result source = compile("SourceNames.java", """
                package example;
                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                @Data.Repository @Data.Provider("jdbc")
                interface SourceNames {
                    @Jdbc.Statement("${application.sql.find}")
                    String find(String arg0);
                }
                """);
        assertThat(String.join("\n", source.diagnostics()), source.success(), is(true));
    }

    /**
     * A child can restore the declared binding name without rebuilding its parent.
     */
    @Test
    void acceptsSourceRedeclarationWhenParentNamesAreUnavailable() {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.find}")
                    T find(String name);
                }
                """, false, """
                extends Parent<String> {
                    @Override @Jdbc.Statement("${application.sql.find}")
                    String find(String name);
                }
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * Parameterless configured selection and positional literals do not require names.
     */
    @Test
    void acceptsParameterlessConfiguredAndPositionalLiteralParentsWithoutNames() {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.count}")
                    String count();
                    @Jdbc.Statement("SELECT ?")
                    T find(String name);
                }
                """, false, "extends Parent<String> {}");
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * Nested declaring interfaces retain names in their own class files.
     */
    @Test
    void resolvesRetainedNamesFromNestedDeclaringInterfaces() {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    interface Nested {
                        @Jdbc.Statement("${application.sql.find}")
                        String find(String name);
                    }
                }
                """, true, "extends Parent.Nested {}");
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
    }

    /**
     * Retained aliases supply configured input identities without Java parameter metadata.
     */
    @Test
    void acceptsConfiguredAliasesFromCompiledGenericParentsWithoutNames() throws IOException {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.find}")
                    T find(@Data.Param("lookup") T original);
                    @Jdbc.Statement("${application.sql.rename}")
                    @Jdbc.Execution(Jdbc.ExecutionType.UPDATE)
                    int rename(@Data.Param("id") long original, @Data.Param("replacement") T text);
                }
                """, false, """
                extends Parent<String> {
                    @Override @Jdbc.Statement("${application.sql.find}")
                    String find(String jdbcClient);
                }
                """);
        assertThat(String.join("\n", result.diagnostics()), result.success(), is(true));
        String source = Files.readString(result.sourceOutput().resolve("example/Child__Jdbc.java"));
        assertThat(source, containsString("List.of(\"lookup\")"));
        assertThat(source, containsString("GeneratedJdbcData.prepareNamed("));
        assertThat(source, containsString("\"lookup\", JDBCType.VARCHAR"));
        assertThat(Files.exists(result.classOutput().resolve("example/Child__Jdbc.class")), is(true));
    }

    /**
     * A partial alias does not supply the identity of an unrelated unaliased parameter.
     */
    @Test
    void rejectsUnavailableUnaliasedInputsBesideConfiguredAliases() {
        TestCompiler.Result result = compileInherited("""
                public interface Parent<T> {
                    @Jdbc.Statement("${application.sql.find}")
                    T find(@Data.Param("lookup") T original, String missing);
                }
                """, false, "extends Parent<String> {}");
        assertThat(result.success(), is(false));
        assertThat(String.join("\n", result.diagnostics()), containsString("parameter 2"));
        assertThat(String.join("\n", result.diagnostics()), containsString("Declare @Data.Param"));
    }

    private static TestCompiler.Result compileInherited(String parentBody, boolean preserveNames, String childDeclaration) {
        TestCompiler.Builder parentCompiler = TestCompiler.builder().currentRelease().printDiagnostics(false)
                .addClasspath(List.of(Config.class, OptionalValue.class, RuntimeType.class, Data.class, JdbcClient.class))
                .addSource("Parent.java", """
                        package example;
                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;
                        %s
                        """.formatted(parentBody));
        if (preserveNames) {
            parentCompiler.addOption("-parameters");
        }
        TestCompiler.Result parent = parentCompiler.build().compile();
        assertThat(String.join("\n", parent.diagnostics()), parent.success(), is(true));
        return TestCompiler.builder().currentRelease().printDiagnostics(false)
                .addProcessor(AptProcessor::new)
                .addClasspath(List.of(Config.class, OptionalValue.class, RuntimeType.class, Data.class, JdbcClient.class,
                        Service.class, Tx.class,
                        Generated.class, TypeName.class, DataGeneratorProvider.class, RepositoryCodegenProvider.class,
                        JdbcRepositoryGeneratorProvider.class))
                .addClasspathEntry(parent.classOutput())
                .addSource("Child.java", """
                        package example;
                        import io.helidon.data.Data;
                        import io.helidon.data.jdbc.Jdbc;
                        @Data.Repository @Data.Provider("jdbc")
                        public interface Child %s
                        """.formatted(childDeclaration))
                .build().compile();
    }

    private static TestCompiler.Result compile(String fileName, String source) {
        return compiler().addSource(fileName, source).build().compile();
    }

    private static TestCompiler.Builder compiler() {
        return TestCompiler.builder()
                .currentRelease()
                .printDiagnostics(false)
                .addProcessor(AptProcessor::new)
                .addClasspath(List.of(Config.class, OptionalValue.class, RuntimeType.class,
                                      Data.class,
                                      JdbcClient.class,
                                      Service.class,
                                      Tx.class,
                                      Generated.class,
                                      TypeName.class,
                                      DataGeneratorProvider.class,
                                      RepositoryCodegenProvider.class,
                                      JdbcRepositoryGeneratorProvider.class));
    }

    private static TestCompiler.Builder timeoutRepositoryCompiler(int seconds) {
        return timeoutRepositoryCompiler("@Jdbc.QueryTimeout(" + seconds + ")");
    }

    private static TestCompiler.Builder timeoutRepositoryCompiler(String annotation) {
        return compiler().addSource("TimeoutProbe.java", """
                package example;

                import java.util.concurrent.TimeUnit;
                import java.util.function.Supplier;

                import io.helidon.data.Data;
                import io.helidon.data.jdbc.Jdbc;
                import io.helidon.data.jdbc.JdbcClient;

                public record TimeoutProbe(JdbcClient client) implements Supplier<String> {
                    @Override
                    public String get() {
                        return new TimeoutRepository__Jdbc(client).find();
                    }
                }

                @Data.Repository
                @Data.Provider("jdbc")
                interface TimeoutRepository extends TimeoutParent {
                    @Jdbc.Statement("SELECT VALUE FROM TEST_VALUE")
                    %s
                    String find();
                }
                """.formatted(annotation));
    }

    private static void assertStableTimeoutHolder(Path workDir,
                                                  String applicationType,
                                                  List<Path> dependencies,
                                                  List<String> expectedClasses)
            throws IOException, ReflectiveOperationException, SQLException {
        Path previousClassOutput = null;
        for (int seconds = 1; seconds <= 3; seconds++) {
            TestCompiler.Builder compiler = timeoutRepositoryCompiler(seconds)
                    .workDir(workDir)
                    .addSource("TimeoutParent.java", """
                            package example;

                            import io.helidon.common.Generated;

                            interface TimeoutParent {
                            }

                            %s
                            """.formatted(applicationType));
            dependencies.forEach(compiler::addClasspathEntry);
            if (previousClassOutput != null) {
                compiler.addClasspathEntry(previousClassOutput);
            }

            TestCompiler.Result result = compiler.build().compile();
            assertAnnotatedTimeout(result, seconds, dependencies.toArray(Path[]::new));
            try (var classes = Files.list(result.classOutput().resolve("example"))) {
                assertThat("Holder classes for the compilation with timeout " + seconds,
                           classes.map(path -> path.getFileName().toString())
                                   .filter(name -> name.startsWith(TIMEOUT_HOLDER_NAME))
                                   .sorted()
                                   .toList(),
                           is(expectedClasses));
            }
            previousClassOutput = result.classOutput();
        }
    }

    private static void assertAnnotatedTimeout(TestCompiler.Result result, int seconds, Path... additionalClassOutputs)
            throws IOException, ReflectiveOperationException, SQLException {
        assertAnnotatedTimeout("Compilation with timeout " + seconds, result, seconds, additionalClassOutputs);
    }

    private static void assertAnnotatedTimeout(String caseDescription,
                                              TestCompiler.Result result,
                                              int seconds,
                                              Path... additionalClassOutputs)
            throws IOException, ReflectiveOperationException, SQLException {
        assertThat(caseDescription + "\n" + String.join("\n", result.diagnostics()), result.success(), is(true));
        URL[] classOutputs = new URL[additionalClassOutputs.length + 1];
        classOutputs[0] = result.classOutput().toUri().toURL();
        for (int index = 0; index < additionalClassOutputs.length; index++) {
            classOutputs[index + 1] = additionalClassOutputs[index].toUri().toURL();
        }

        DataSource source = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class, caseDescription);
        ResultSet rows = mock(ResultSet.class);
        ResultSetMetaData metadata = mock(ResultSetMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement("SELECT VALUE FROM TEST_VALUE")).thenReturn(statement);
        when(statement.execute()).thenReturn(true);
        when(statement.getResultSet()).thenReturn(rows);
        when(statement.getLargeUpdateCount()).thenReturn(-1L);
        when(rows.next()).thenReturn(true, false);
        when(rows.getMetaData()).thenReturn(metadata);
        when(metadata.getColumnCount()).thenReturn(1);
        when(rows.getString(1)).thenReturn("expected");
        JdbcClient client = JdbcClient.builder().dataSource(source)
                .statementQueryTimeout(Duration.ofSeconds(99)).build();

        try (URLClassLoader loader = new URLClassLoader(classOutputs, JdbcClient.class.getClassLoader())) {
            Supplier<?> query = loader.loadClass("example.TimeoutProbe")
                    .asSubclass(Supplier.class)
                    .getConstructor(JdbcClient.class)
                    .newInstance(client);
            assertThat(caseDescription, query.get(), is("expected"));
            InOrder setup = inOrder(statement);
            setup.verify(statement).setPoolable(false);
            setup.verify(statement).setQueryTimeout(seconds);
            setup.verify(statement).execute();
            setup.verify(statement).close();
        }
    }
}
