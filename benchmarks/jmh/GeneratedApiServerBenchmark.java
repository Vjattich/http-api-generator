package benchmarks.jmh;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.*;

/** Runs JMH over HTTP/1.1 loopback against a freshly generated server. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 6, time = 1)
@Fork(value = 3, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
public class GeneratedApiServerBenchmark {
    private static final String FORM = "application/x-www-form-urlencoded";
    private static final String BODY = "InvId=123&OutSum=10.00&CurrencyIn=RUB&Commission=0"
            + "&TrsId=transaction&Status=SUCCESS&custom=&AccountType=BANK_CARD&PayerPhone=15550001000"
            + "&BalanceAmount=10.00&BalanceCurrency=RUB&SignatureValue=example";

    public static void main(String[] args) throws Exception {
        boolean checksOnly = args.length > 0 && "--checks-only".equals(args[0]);
        Path benchmark = (Files.isRegularFile(Path.of("server.http"))
                ? Path.of(".") : Path.of("benchmarks", "jmh")).toAbsolutePath().normalize();
        Path repoRoot = benchmark.resolve("../..").normalize();
        Path build = Files.createTempDirectory("build-api-server-jmh-");
        try {
            Path bin = Path.of(System.getProperty("java.home"), "bin");
            String java = bin.resolve("java").toString();
            String javac = bin.resolve("javac").toString();
            Path classes = Files.createDirectory(build.resolve("classes"));
            String libraries = repoRoot.resolve("lib") + File.separator + "*";
            run(List.of(java, repoRoot.resolve("BuildServerApi.java").toString(),
                    benchmark.resolve("server.http").toString(), build.toString()));

            Path generated = build.resolve("Server.java");
            Files.writeString(generated, "package benchmarks.jmh;\n\n" + Files.readString(generated));
            Path fixture = Files.writeString(build.resolve("ServerBenchmarkFixture.java"), FIXTURE);
            run(List.of(javac, "-encoding", "UTF-8", "-Xlint:all", "-Werror",
                    "-classpath", libraries, "-processor", "org.openjdk.jmh.generators.BenchmarkProcessor",
                    "-d", classes.toString(), benchmark.resolve("GeneratedApiServerBenchmark.java").toString(),
                    generated.toString(), fixture.toString()));

            String cp = classes + File.pathSeparator + libraries;
            run(List.of(java, "-classpath", cp, Checks.class.getName()));
            if (!checksOnly) {
                var command = new ArrayList<>(List.of(java, "-classpath", cp, "org.openjdk.jmh.Main"));
                command.addAll(Arrays.asList(args));
                run(command);
            }
        } finally {
            List<Path> files;
            try (var paths = Files.walk(build)) {
                files = paths.sorted(Comparator.reverseOrder()).toList();
            }
            for (Path file : files) Files.delete(file);
        }
    }

    private static void run(List<String> command) throws IOException, InterruptedException {
        int exitCode = new ProcessBuilder(command).inheritIO().start().waitFor();
        if (exitCode != 0) throw new IOException("Command failed with exit code " + exitCode + ": " + command);
    }

    public interface RunningServer extends AutoCloseable {
        InetSocketAddress address();

        @Override
        void close();
    }

    @State(Scope.Benchmark)
    public static class Loopback implements AutoCloseable {
        private RunningServer server;
        private HttpClient client;
        private URI base;
        private HttpRequest done;
        private HttpRequest fail;

        @Setup(Level.Trial)
        public void setUp() throws Exception {
            try {
                server = (RunningServer) Class.forName("benchmarks.jmh.ServerBenchmarkFixture")
                        .getConstructor().newInstance();
                InetSocketAddress address = server.address();
                base = new URI("http", null, address.getAddress().getHostAddress(), address.getPort(), "/", null, null);
                client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
                done = callback("/ok", BODY, FORM);
                fail = callback("/fail", BODY, FORM);
            } catch (Exception | Error failure) {
                close();
                throw failure;
            }
        }

        private HttpRequest callback(String path, String body, String contentType) {
            return HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer benchmark")
                    .header("Content-Type", contentType)
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        }

        @Override
        @TearDown(Level.Trial)
        public void close() {
            try {
                if (client != null) client.close();
            } finally {
                if (server != null) server.close();
            }
        }
    }

    @Benchmark
    public int emptyResponse(Loopback loopback) throws IOException, InterruptedException {
        var response = loopback.client.send(loopback.done, HttpResponse.BodyHandlers.discarding());
        assertStatus(204, response);
        return response.statusCode();
    }

    @Benchmark
    public byte[] jsonResponse(Loopback loopback) throws IOException, InterruptedException {
        var response = loopback.client.send(loopback.fail, HttpResponse.BodyHandlers.ofByteArray());
        assertStatus(200, response);
        return response.body();
    }

    public static final class Checks {
        public static void main(String[] args) throws Exception {
            try (var loopback = new Loopback()) {
                loopback.setUp();
                var empty = loopback.client.send(loopback.done, HttpResponse.BodyHandlers.ofString());
                assertStatus(204, empty);
                assertEqual("", empty.body());

                var json = loopback.client.send(loopback.fail, HttpResponse.BodyHandlers.ofString());
                assertStatus(200, json);
                assertEqual("application/json", json.headers().firstValue("Content-Type").orElseThrow());
                assertEqual("{\"retryCode\":\"retry-123\"}", json.body());
                var quoted = loopback.callback("/fail", BODY.replace("InvId=123", "InvId=a%22%5Cb"), FORM);
                var quotedJson = loopback.client.send(quoted, HttpResponse.BodyHandlers.ofString());
                assertStatus(200, quotedJson);
                assertEqual("{\"retryCode\":\"retry-a\\\"\\\\b\"}", quotedJson.body());

                String id = URLEncoder.encode("a\"\\\n\u0001é😀", StandardCharsets.UTF_8);
                var escaped = loopback.callback("/fail", BODY.replace("InvId=123", "InvId=" + id), FORM);
                var escapedJson = loopback.client.send(escaped, HttpResponse.BodyHandlers.ofString());
                assertStatus(200, escapedJson);
                assertEqual("{\"retryCode\":\"retry-a\\\"\\\\\\n\\u0001é😀\"}", escapedJson.body());

                var wrongCurrency = loopback.callback("/ok", BODY.replace("CurrencyIn=RUB", "CurrencyIn=USD"), FORM);
                assertStatus(400, loopback.client.send(wrongCurrency, HttpResponse.BodyHandlers.discarding()));
                for (String invalid : List.of(BODY + "&%49nvId=456", BODY + "&", BODY.replace("&custom=", ""),
                        BODY.replace("InvId=123", "InvId=%"), BODY.replace("InvId=123", "InvId=%C0%AF"))) {
                    var request = loopback.callback("/fail", invalid, FORM);
                    assertStatus(400, loopback.client.send(request, HttpResponse.BodyHandlers.discarding()));
                }
                var reordered = loopback.callback("/fail", BODY.substring("InvId=123&".length()) + "&%49nvId=", FORM);
                var emptyId = loopback.client.send(reordered, HttpResponse.BodyHandlers.ofString());
                assertStatus(200, emptyId);
                assertEqual("{\"retryCode\":\"retry-\"}", emptyId.body());
                var wrongType = loopback.callback("/ok", BODY, "text/plain");
                assertStatus(415, loopback.client.send(wrongType, HttpResponse.BodyHandlers.discarding()));
                var get = HttpRequest.newBuilder(loopback.base.resolve("/ok")).GET().build();
                var wrongMethod = loopback.client.send(get, HttpResponse.BodyHandlers.discarding());
                assertStatus(405, wrongMethod);
                assertEqual("POST", wrongMethod.headers().firstValue("Allow").orElseThrow());
            }
            System.out.println("GeneratedApiServerBenchmark self-checks passed.");
        }
    }

    private static void assertStatus(int expected, HttpResponse<?> response) {
        if (response.statusCode() != expected) {
            throw new AssertionError("Expected status " + expected + ", got " + response.statusCode());
        }
    }

    private static void assertEqual(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    // Compile the typed handler against the newly generated class for every run.
    private static final String FIXTURE = """
            package benchmarks.jmh;

            import com.sun.net.httpserver.HttpServer;
            import java.io.IOException;
            import java.net.InetAddress;
            import java.net.InetSocketAddress;

            public final class ServerBenchmarkFixture implements GeneratedApiServerBenchmark.RunningServer {
                private final Server server;

                public ServerBenchmarkFixture() throws IOException {
                    var handler = new Server.Handler() {
                        @Override
                        public void paymentDoneCallback(Server.PaymentDoneCallbackRequest request) {
                            if (!"benchmark".equals(request.bearerToken())) {
                                throw new IllegalArgumentException("Unexpected callback token");
                            }
                        }

                        @Override
                        public Server.PaymentFailCallbackResponse paymentFailCallback(
                                Server.PaymentFailCallbackRequest request) {
                            return new Server.PaymentFailCallbackResponse("retry-" + request.invId());
                        }
                    };
                    var address = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
                    server = new Server(HttpServer.create(address, 0), handler);
                    server.start();
                }

                @Override
                public InetSocketAddress address() {
                    return server.address();
                }

                @Override
                public void close() {
                    server.close();
                }
            }
            """;
}
