package benchmarks.jmh;

import java.io.File;
import java.io.IOException;
import java.net.Authenticator;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.openjdk.jmh.annotations.*;

/**
 * Self-contained JMH benchmark & verification suite for BuildClientApi-generated clients.
 *
 * <p>Run from repo root or benchmarks/jmh:
 * <pre>
 *   java -cp "lib/*" benchmarks/jmh/GeneratedApiBenchmark.java [jmh-args...]
 *   java -cp "lib/*" benchmarks/jmh/GeneratedApiBenchmark.java --checks-only
 * </pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 6, time = 1)
@Fork(value = 3, jvmArgsAppend = {"-Xms256m", "-Xmx256m"})
public class GeneratedApiClientBenchmark {
    public static void main(String[] args) throws Exception {
        boolean checksOnly = args.length > 0 && "--checks-only".equals(args[0]);
        Path benchmark = (Files.isRegularFile(Path.of("catalog.http"))
                ? Path.of(".") : Path.of("benchmarks", "jmh")).toAbsolutePath().normalize();
        Path repoRoot = benchmark.resolve("../..").normalize();
        Path build = Files.createTempDirectory("build-api-jmh-");
        try {
            Path jdkBin = Path.of(System.getProperty("java.home"), "bin");
            String java = jdkBin.resolve("java").toString();
            String javac = jdkBin.resolve("javac").toString();
            Path classes = Files.createDirectory(build.resolve("classes"));
            String libraries = repoRoot.resolve("lib").toString() + File.separator + "*";
            String generator = repoRoot.resolve("BuildClientApi.java").toString();

            var compile = new ArrayList<>(List.of(javac,
                    "-encoding", "UTF-8", "-Xlint:all,-serial", "-Werror",
                    "-classpath", libraries,
                    "-processor", "org.openjdk.jmh.generators.BenchmarkProcessor",
                    "-d", classes.toString(),
                    benchmark.resolve("GeneratedApiBenchmark.java").toString()));
            for (String fixture : List.of("catalog.http", "pally.http", "telegram-bot.http")) {
                run(List.of(java, "-Dfile.encoding=UTF-8", generator,
                        benchmark.resolve(fixture).toString(), build.toString()));
            }
            for (String client : List.of("CatalogApi.java", "PallyApi.java", "TelegramBotApi.java")) {
                Path source = build.resolve(client);
                Files.writeString(source, "package " + GeneratedApiClientBenchmark.class.getPackageName() + ";\n\n"
                                          + Files.readString(source));
                compile.add(source.toString());
            }
            run(compile);

            String cp = classes + File.pathSeparator + libraries;
            run(List.of(java, "-Dfile.encoding=UTF-8", "-classpath", cp,
                    GeneratedApiClientBenchmark.class.getName() + "$Checks"));
            if (checksOnly) {
                return;
            }

            var command = new ArrayList<>(List.of(java, "-Dfile.encoding=UTF-8", "-classpath", cp,
                    "org.openjdk.jmh.Main"));
            command.addAll(Arrays.asList(args));
            run(command);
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

    /** Standalone correctness checks run automatically against freshly generated clients before JMH. */
    public static final class Checks {
        public static void main(String[] args) throws Exception {
            var transport = RecordingClient.requestOnly();
            var catalog = new CatalogApi(transport, Map.of());
            for (String value : List.of("", "\0 \t+%/&", "AZaz09-_.!*~", "é€😀", "\uD800", "é\uD800+\uDC00")) {
                catalog.search(new CatalogApi.SearchRequest(value));
                String encoded = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
                assertEq("q=" + encoded + "&lang=en", transport.request.uri().getRawQuery());
            }

            for (String token : List.of("-0", "-9223372036854775808", "9223372036854775807", "10.0", "9e3")) {
                long expected = new java.math.BigDecimal(token).longValueExact();
                assertEq(expected, readId(token, false));
                assertEq(expected, readId(token, true));
            }
            for (String token : List.of("01", "1e", "1.1", "9223372036854775808", "-9223372036854775809", "0,")) {
                try {
                    readId(token, false);
                    throw new AssertionError("Accepted " + token);
                } catch (IOException expected) {
                    if (!(expected.getCause() instanceof IllegalArgumentException
                            || expected.getCause() instanceof ArithmeticException)) {
                        throw expected;
                    }
                }
            }

            // Verify JsonBuffer escaping (quotes, newlines, unicode, unpaired surrogate) + path encoding + sendAsync
            var createTransport = RecordingClient.single(
                    "{\"id\":7,\"name\":\"book\",\"note\":\"ok\"}", 13, null);
            var createApi = new CatalogApi(createTransport, Map.of());
            var created = createApi.createItemAsync(
                    new CatalogApi.CreateItemRequest("sci fi/2026", "Book \"A\"\n", "café\uD800😀")).join();
            assertEq(new CatalogApi.CreateItemResponse(7L, "book", "ok"), created);
            assertEq("/categories/sci%20fi%2F2026/items", createTransport.request.uri().getRawPath());
            assertEq("{\"name\":\"Book \\\"A\\\"\\n\",\"note\":\"café?😀\"}", createTransport.bodyAsString());

            // Verify malformed Content-Length header does not crash subscriber
            var badClTransport = RecordingClient.chunked(
                    "{\"items\":[{\"id\":9,\"name\":\"x\",\"enabled\":false}]}", 7, 5, "not-a-number");
            var badClApi = new CatalogApi(badClTransport, Map.of());
            assertEq(9L, badClApi.items(new CatalogApi.ItemsRequest()).items().getFirst().id());

            System.out.println("GeneratedApiBenchmark self-checks passed.");
        }

        private static long readId(String token, boolean chunked) throws Exception {
            String json = "{\"items\" : [ {\"extra\":[true,{}], \"\\u0069d\":" + token + "} ] }";
            var transport = chunked
                    ? RecordingClient.chunked(json, 11, 9, Integer.toString(json.length()))
                    : RecordingClient.single(json, 9, null);
            var api = new CatalogApi(transport, Map.of());
            return api.items(new CatalogApi.ItemsRequest()).items().getFirst().id();
        }
    }

    @State(Scope.Thread)
    public static class Search {
        @Param({"plain", "space + café", "omitted"})
        String query;
        CatalogApi api;
        RecordingClient transport;
        CatalogApi.SearchRequest[] arguments;
        int next;

        @Setup
        public void setup() throws Exception {
            transport = RecordingClient.requestOnly();
            api = new CatalogApi(transport, Map.of());
            arguments = switch (query) {
                case "omitted" -> new CatalogApi.SearchRequest[] {
                        new CatalogApi.SearchRequest(null)
                };
                case "plain" -> new CatalogApi.SearchRequest[] {
                        new CatalogApi.SearchRequest("plain"),
                        new CatalogApi.SearchRequest("books_2026"),
                        new CatalogApi.SearchRequest("item-42.v1"),
                        new CatalogApi.SearchRequest("catalog")
                };
                default -> new CatalogApi.SearchRequest[] {
                        new CatalogApi.SearchRequest("space + café"),
                        new CatalogApi.SearchRequest("tea & coffee"),
                        new CatalogApi.SearchRequest("100% pure/raw"),
                        new CatalogApi.SearchRequest("hello 😀 world")
                };
            };
            for (var req : arguments) {
                api.search(req);
                String expected = req.query() == null
                        ? "lang=en"
                        : "q=" + URLEncoder.encode(req.query(), StandardCharsets.UTF_8).replace("+", "%20") + "&lang=en";
                var uri = transport.request.uri();
                if (!expected.equals(uri.getRawQuery()) || !"results".equals(uri.getFragment())) {
                    throw new AssertionError(uri);
                }
            }
        }

        CatalogApi.SearchRequest nextRequest() {
            return arguments[next++ & (arguments.length - 1)];
        }
    }

    @State(Scope.Thread)
    public static class CatalogCreate {
        CatalogApi api;
        RecordingClient transport;
        CatalogApi.CreateItemRequest[] arguments;
        int next;

        @Setup
        public void setup() throws Exception {
            transport = RecordingClient.single("{\"id\":1234,\"name\":\"item\",\"note\":\"saved\"}", 0, null);
            api = new CatalogApi(transport, Map.of());
            arguments = new CatalogApi.CreateItemRequest[] {
                    new CatalogApi.CreateItemRequest("books", "Clean Code", "Plain ASCII note"),
                    new CatalogApi.CreateItemRequest("sci fi", "Book \"A\"", "Line 1\nLine 2\tOK"),
                    new CatalogApi.CreateItemRequest("café", "Espresso", "Price: 5€ ☕"),
                    new CatalogApi.CreateItemRequest("tech/java", "JDK 26", "Fast \\ vertical")
            };
            String[] expectedPaths = {
                    "/categories/books/items",
                    "/categories/sci%20fi/items",
                    "/categories/caf%C3%A9/items",
                    "/categories/tech%2Fjava/items"
            };
            String[] expectedBodies = {
                    "{\"name\":\"Clean Code\",\"note\":\"Plain ASCII note\"}",
                    "{\"name\":\"Book \\\"A\\\"\",\"note\":\"Line 1\\nLine 2\\tOK\"}",
                    "{\"name\":\"Espresso\",\"note\":\"Price: 5€ ☕\"}",
                    "{\"name\":\"JDK 26\",\"note\":\"Fast \\\\ vertical\"}"
            };
            var expected = new CatalogApi.CreateItemResponse(1234L, "item", "saved");
            for (int i = 0; i < arguments.length; i++) {
                var res = api.createItem(arguments[i]);
                assertEq(expected, res);
                requireRequest(transport, "POST", expectedPaths[i]);
                assertEq(expectedBodies[i], transport.bodyAsString());
            }
        }

        CatalogApi.CreateItemRequest nextRequest() {
            return arguments[next++ & 3];
        }
    }

    @State(Scope.Thread)
    public static class Items {
        @Param({"1", "100"})
        int count;
        @Param({"compact", "spaced"})
        String format;
        CatalogApi api;
        final CatalogApi.ItemsRequest arguments = new CatalogApi.ItemsRequest();

        @Setup
        public void setup() throws Exception {
            String json = buildItemsJson(count, format);
            api = new CatalogApi(RecordingClient.single(json, 0, null), Map.of());
            verifyItems(api.items(arguments).items(), count);
        }
    }

    @State(Scope.Thread)
    public static class ItemsChunked {
        CatalogApi api;
        final CatalogApi.ItemsRequest arguments = new CatalogApi.ItemsRequest();

        @Setup
        public void setup() throws Exception {
            String json = buildItemsJson(100, "compact");
            int byteLen = json.getBytes(StandardCharsets.UTF_8).length;
            api = new CatalogApi(RecordingClient.chunked(json, 512, 16, Integer.toString(byteLen)), Map.of());
            verifyItems(api.items(arguments).items(), 100);
        }
    }

    private static String buildItemsJson(int count, String format) {
        var items = new ArrayList<String>(count);
        for (int i = 0; i < count; i++) {
            boolean enabled = (i & 1) == 0;
            String fields = format.equals("compact")
                    ? "\"id\":" + (123400 + i) + ",\"enabled\":" + enabled + ",\"name\":\"item" + (i & 7) + "\""
                    : "\n  \"id\" : " + (123400 + i) + ",\t\"enabled\" : " + enabled + ", \"name\" : \"item" + (i & 7) + "\" ";
            items.add("{" + fields + ",\"extra\":[null,{\"x\":" + i + "}]}");
        }
        return "{\"items\":[" + String.join(",", items) + "]}";
    }

    private static void verifyItems(List<CatalogApi.ItemsResponse.Items> result, int count) {
        if (result.size() != count) throw new AssertionError(result.size());
        for (int i = 0; i < count; i++) {
            var expected = new CatalogApi.ItemsResponse.Items(123400L + i, "item" + (i & 7), (i & 1) == 0);
            assertEq(expected, result.get(i));
        }
    }

    @State(Scope.Thread)
    public static class Pally {
        PallyApi createApi;
        PallyApi listApi;
        RecordingClient listTransport;
        final PallyApi.CreateLinkRequest createArguments = new PallyApi.CreateLinkRequest();
        PallyApi.ListPaymentLinksRequest[] listArguments;
        int next;

        @Setup
        public void setup() throws Exception {
            var variables = Map.of("bearerToken", "benchmark-token");
            var createTransport = RecordingClient.single(
                    """
                    {"success":"123","pageLink":"https://example.invalid/pay/123"}
                    """, 0, null);
            createApi = new PallyApi(createTransport, variables);
            var created = createApi.createLink(createArguments);
            assertEq(new PallyApi.CreateLinkResponse("123", "https://example.invalid/pay/123"), created);
            requireRequest(createTransport, "POST", "/api/v1/bill/create");
            assertEq("description=GTA IV&name=GTA IV&custom=GTA IV&order_id=GTA IV&amount=5&type=multi|normal"
                    + "&shop_id=benchmark1&currency_in=RUB&account_currency=RUB&payment_method=SBP&notification%5Bmail%5D=1",
                    createTransport.bodyAsString());

            listTransport = RecordingClient.requestOnly();
            listApi = new PallyApi(listTransport, variables);
            listArguments = new PallyApi.ListPaymentLinksRequest[] {
                    new PallyApi.ListPaymentLinksRequest("benchmark1", "next+/="),
                    new PallyApi.ListPaymentLinksRequest("shop-2", "cursor_99"),
                    new PallyApi.ListPaymentLinksRequest("benchmark1", null),
                    new PallyApi.ListPaymentLinksRequest("shop_3", "a b&c=d")
            };
            String[] expectedQueries = {
                    "per_page=10&shop_id=benchmark1&cursor=next%2B%2F%3D",
                    "per_page=10&shop_id=shop-2&cursor=cursor_99",
                    "per_page=10&shop_id=benchmark1",
                    "per_page=10&shop_id=shop_3&cursor=a%20b%26c%3Dd"
            };
            for (int i = 0; i < listArguments.length; i++) {
                listApi.listPaymentLinks(listArguments[i]);
                requireRequest(listTransport, "GET", "/api/v1/bill/search");
                var request = listTransport.request;
                assertEq(expectedQueries[i], request.uri().getRawQuery());
                assertEq("Bearer benchmark-token", request.headers().firstValue("Authorization").orElseThrow());
            }
        }

        PallyApi.ListPaymentLinksRequest nextListRequest() {
            return listArguments[next++ & 3];
        }
    }

    @State(Scope.Thread)
    public static class TelegramUpdates {
        @Param({"1", "100"})
        int count;
        TelegramBotApi api;
        final TelegramBotApi.GetUpdatesRequest arguments =
                new TelegramBotApi.GetUpdatesRequest("42", "0", "[\"message\",\"callback_query\"]");

        @Setup
        public void setup() throws Exception {
            var updates = new ArrayList<String>(count);
            for (int id = 0; id < count; id++) {
                String update = (id % 2 == 0)
                        ? """
                          "message":{"message_id":1,"chat":{"id":2},"text":"hello"}
                          """
                        : """
                          "callback_query":{"id":"example","message":{"message_id":1,"chat":{"id":2},"text":"hello"},"data":"button"}
                          """;
                updates.add("{\"update_id\":" + id + "," + update + "}");
            }
            var transport = RecordingClient.single(
                    "{\"ok\":true,\"result\":[" + String.join(",", updates) + "]}", 0, null);
            api = new TelegramBotApi(transport, Map.of("botToken", "benchmark-token"));
            var response = api.getUpdates(arguments);
            requireRequest(transport, "POST", "/botbenchmark-token/getUpdates");
            assertEq("offset=42&timeout=0&allowed_updates=%5B%22message%22%2C%22callback_query%22%5D",
                    transport.bodyAsString());
            if (!Boolean.TRUE.equals(response.ok()) || response.result().size() != count) {
                throw new AssertionError(response);
            }
            var message = new TelegramBotApi.Message(1L, new TelegramBotApi.Chat(2L), "hello");
            for (int id = 0; id < count; id++) {
                var expected = (id % 2 == 0)
                        ? new TelegramBotApi.GetUpdatesResponse.Result((long) id, message, null)
                        : new TelegramBotApi.GetUpdatesResponse.Result((long) id, null,
                                new TelegramBotApi.GetUpdatesResponse.CallbackQuery("example", message, "button"));
                assertEq(expected, response.result().get(id));
            }
        }
    }

    @State(Scope.Thread)
    public static class TelegramActions {
        TelegramBotApi messageApi;
        TelegramBotApi actionApi;
        final TelegramBotApi.SendMessageRequest[] sendArguments = {
                new TelegramBotApi.SendMessageRequest("2", "hello + &", null),
                new TelegramBotApi.SendMessageRequest("42", "plain_text", null),
                new TelegramBotApi.SendMessageRequest("100", "café ☕", "{\"remove_keyboard\":true}"),
                new TelegramBotApi.SendMessageRequest("7", "hi there!", null)
        };
        final TelegramBotApi.EditMessageTextRequest editArguments =
                new TelegramBotApi.EditMessageTextRequest("2", "1", "<b>hello</b>",
                        "{\"inline_keyboard\":[[{\"text\":\"OK\",\"callback_data\":\"button\"}]]}");
        final TelegramBotApi.AnswerCallbackQueryRequest answerArguments =
                new TelegramBotApi.AnswerCallbackQueryRequest("example");
        final TelegramBotApi.DeleteMessageRequest deleteArguments =
                new TelegramBotApi.DeleteMessageRequest("2", "1");
        int nextSend;

        @Setup
        public void setup() throws Exception {
            var variables = Map.of("botToken", "benchmark-token");
            var messageTransport = RecordingClient.single(
                    """
                    {"ok":true,"result":{"message_id":1,"chat":{"id":2},"text":"hello"}}
                    """, 0, null);
            messageApi = new TelegramBotApi(messageTransport, variables);
            var message = new TelegramBotApi.Message(1L, new TelegramBotApi.Chat(2L), "hello");
            String[] expectedSendBodies = {
                    "chat_id=2&text=hello+%2B+%26",
                    "chat_id=42&text=plain_text",
                    "chat_id=100&text=caf%C3%A9+%E2%98%95&reply_markup=%7B%22remove_keyboard%22%3Atrue%7D",
                    "chat_id=7&text=hi+there%21"
            };
            for (int i = 0; i < sendArguments.length; i++) {
                var sent = messageApi.sendMessage(sendArguments[i]);
                assertEq(new TelegramBotApi.SendMessageResponse(true, message), sent);
                requireRequest(messageTransport, "POST", "/botbenchmark-token/sendMessage");
                assertEq(expectedSendBodies[i], messageTransport.bodyAsString());
            }

            var edited = messageApi.editMessageText(editArguments);
            assertEq(new TelegramBotApi.EditMessageTextResponse(true, message), edited);
            requireRequest(messageTransport, "POST", "/botbenchmark-token/editMessageText");
            assertEq("chat_id=2&message_id=1&text=%3Cb%3Ehello%3C%2Fb%3E&parse_mode=HTML&reply_markup="
                    + "%7B%22inline_keyboard%22%3A%5B%5B%7B%22text%22%3A%22OK%22%2C%22callback_data%22%3A%22button%22%7D%5D%5D%7D",
                    messageTransport.bodyAsString());

            var actionTransport = RecordingClient.single("{\"ok\":true,\"result\":true}", 0, null);
            actionApi = new TelegramBotApi(actionTransport, variables);
            var answered = actionApi.answerCallbackQuery(answerArguments);
            assertEq(new TelegramBotApi.AnswerCallbackQueryResponse(true, true), answered);
            requireRequest(actionTransport, "POST", "/botbenchmark-token/answerCallbackQuery");
            assertEq("callback_query_id=example", actionTransport.bodyAsString());

            var deleted = actionApi.deleteMessage(deleteArguments);
            assertEq(new TelegramBotApi.DeleteMessageResponse(true, true), deleted);
            requireRequest(actionTransport, "POST", "/botbenchmark-token/deleteMessage");
            assertEq("chat_id=2&message_id=1", actionTransport.bodyAsString());
        }

        TelegramBotApi.SendMessageRequest nextSendRequest() {
            return sendArguments[nextSend++ & 3];
        }
    }

    private static void requireRequest(RecordingClient transport, String method, String path) {
        var request = transport.request;
        if (!method.equals(request.method()) || !path.equals(request.uri().getRawPath())) {
            throw new AssertionError(request);
        }
    }

    private static void assertEq(Object expected, Object actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected <" + expected + "> but got <" + actual + ">");
        }
    }

    @Benchmark
    public HttpRequest buildSearchRequest(Search state) throws Exception {
        state.api.search(state.nextRequest());
        return state.transport.request;
    }

    @Benchmark
    public CatalogApi.CreateItemResponse catalogCreateItem(CatalogCreate state) throws Exception {
        return state.api.createItem(state.nextRequest());
    }

    @Benchmark
    public CatalogApi.ItemsResponse readItems(Items state) throws Exception {
        return state.api.items(state.arguments);
    }

    @Benchmark
    public CatalogApi.ItemsResponse readItemsChunked(ItemsChunked state) throws Exception {
        return state.api.items(state.arguments);
    }

    @Benchmark
    public PallyApi.CreateLinkResponse pallyCreateLink(Pally state) throws Exception {
        return state.createApi.createLink(state.createArguments);
    }

    @Benchmark
    public HttpRequest pallyListPaymentLinks(Pally state) throws Exception {
        state.listApi.listPaymentLinks(state.nextListRequest());
        return state.listTransport.request;
    }

    @Benchmark
    public TelegramBotApi.GetUpdatesResponse telegramGetUpdates(TelegramUpdates state) throws Exception {
        return state.api.getUpdates(state.arguments);
    }

    @Benchmark
    public TelegramBotApi.SendMessageResponse telegramSendMessage(TelegramActions state) throws Exception {
        return state.messageApi.sendMessage(state.nextSendRequest());
    }

    @Benchmark
    public TelegramBotApi.EditMessageTextResponse telegramEditMessageText(TelegramActions state) throws Exception {
        return state.messageApi.editMessageText(state.editArguments);
    }

    @Benchmark
    public TelegramBotApi.AnswerCallbackQueryResponse telegramAnswerCallbackQuery(TelegramActions state) throws Exception {
        return state.actionApi.answerCallbackQuery(state.answerArguments);
    }

    @Benchmark
    public TelegramBotApi.DeleteMessageResponse telegramDeleteMessage(TelegramActions state) throws Exception {
        return state.actionApi.deleteMessage(state.deleteArguments);
    }

    /**
     * Zero-allocation per-thread synchronous test transport that replays single-buffer or
     * multi-chunk responses with optional non-zero ByteBuffer offsets and custom headers.
     */
    static final class RecordingClient extends HttpClient {
        private static final HttpHeaders EMPTY_HEADERS = HttpHeaders.of(Map.of(), (name, value) -> true);
        private static final Reply<String> EMPTY_RESPONSE = new Reply<>("", EMPTY_HEADERS);
        private static final Flow.Subscription SUBSCRIPTION = new Flow.Subscription() {
            @Override public void request(long count) {}
            @Override public void cancel() {}
        };

        HttpRequest request;
        private final boolean requestOnly;
        private final HttpResponse.ResponseInfo responseInfo;
        private final ByteBuffer[] buffers;
        private final int[] starts;
        private final int[] ends;
        private final List<List<ByteBuffer>> deliveries;
        private final Reply<Object> reusableReply;

        private RecordingClient() {
            this.requestOnly = true;
            this.responseInfo = EMPTY_RESPONSE;
            this.buffers = null;
            this.starts = null;
            this.ends = null;
            this.deliveries = null;
            this.reusableReply = null;
        }

        private RecordingClient(String body, int chunkSize, int arrayOffset, String contentLengthHeader) {
            this.requestOnly = false;
            HttpHeaders headers = contentLengthHeader == null
                    ? EMPTY_HEADERS
                    : HttpHeaders.of(Map.of("content-length", List.of(contentLengthHeader)), (k, v) -> true);
            this.reusableReply = new Reply<>(null, headers);
            this.responseInfo = this.reusableReply;

            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            byte[] backing = new byte[arrayOffset + raw.length + 4];
            System.arraycopy(raw, 0, backing, arrayOffset, raw.length);

            if (chunkSize <= 0 || raw.length <= chunkSize) {
                ByteBuffer bb = ByteBuffer.wrap(backing, arrayOffset, raw.length);
                this.buffers = new ByteBuffer[] {bb};
                this.starts = new int[] {arrayOffset};
                this.ends = new int[] {arrayOffset + raw.length};
                this.deliveries = List.of(List.of(bb));
            } else {
                int count = (raw.length + chunkSize - 1) / chunkSize;
                this.buffers = new ByteBuffer[count];
                this.starts = new int[count];
                this.ends = new int[count];
                var batches = new ArrayList<List<ByteBuffer>>(count);
                for (int i = 0; i < count; i++) {
                    int off = arrayOffset + i * chunkSize;
                    int len = Math.min(chunkSize, raw.length - i * chunkSize);
                    ByteBuffer bb = ByteBuffer.wrap(backing, off, len);
                    this.buffers[i] = bb;
                    this.starts[i] = off;
                    this.ends[i] = off + len;
                    batches.add(List.of(bb));
                }
                this.deliveries = List.copyOf(batches);
            }
        }

        static RecordingClient requestOnly() {
            return new RecordingClient();
        }

        static RecordingClient single(String body, int arrayOffset, String contentLengthHeader) {
            return new RecordingClient(body, 0, arrayOffset, contentLengthHeader);
        }

        static RecordingClient chunked(String body, int chunkSize, int arrayOffset, String contentLengthHeader) {
            return new RecordingClient(body, chunkSize, arrayOffset, contentLengthHeader);
        }

        String bodyAsString() {
            var publisher = request.bodyPublisher().orElseThrow();
            var chunks = new ArrayList<ByteBuffer>();
            publisher.subscribe(new Flow.Subscriber<>() {
                @Override public void onSubscribe(Flow.Subscription s) { s.request(Long.MAX_VALUE); }
                @Override public void onNext(ByteBuffer item) {
                    byte[] copy = new byte[item.remaining()];
                    item.get(copy);
                    chunks.add(ByteBuffer.wrap(copy));
                }
                @Override public void onError(Throwable t) { throw new RuntimeException(t); }
                @Override public void onComplete() {}
            });
            int total = 0;
            for (ByteBuffer b : chunks) total += b.remaining();
            byte[] all = new byte[total];
            int pos = 0;
            for (ByteBuffer b : chunks) {
                int rem = b.remaining();
                b.get(all, pos, rem);
                pos += rem;
            }
            return new String(all, StandardCharsets.UTF_8);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            this.request = request;
            if (requestOnly) return (HttpResponse<T>) EMPTY_RESPONSE;

            var subscriber = handler.apply(responseInfo);
            subscriber.onSubscribe(SUBSCRIPTION);
            for (int i = 0; i < buffers.length; i++) {
                buffers[i].limit(ends[i]).position(starts[i]);
                subscriber.onNext(deliveries.get(i));
            }
            subscriber.onComplete();
            reusableReply.body = subscriber.getBody().toCompletableFuture().join();
            return (HttpResponse<T>) reusableReply;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            return CompletableFuture.completedFuture(send(request, handler));
        }

        private static final class Reply<T> implements HttpResponse<T>, HttpResponse.ResponseInfo {
            T body;
            private final HttpHeaders headers;

            Reply(T body, HttpHeaders headers) {
                this.body = body;
                this.headers = headers;
            }

            @Override public int statusCode() { return 200; }
            @Override public T body() { return body; }
            @Override public HttpRequest request() { throw new UnsupportedOperationException(); }
            @Override public URI uri() { throw new UnsupportedOperationException(); }
            @Override public HttpHeaders headers() { return headers; }
            @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
            @Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
            @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        }

        @Override public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest r, HttpResponse.BodyHandler<T> h,
                HttpResponse.PushPromiseHandler<T> p) { throw new UnsupportedOperationException(); }
        @Override public Optional<CookieHandler> cookieHandler() { return Optional.empty(); }
        @Override public Optional<Duration> connectTimeout() { return Optional.empty(); }
        @Override public Optional<ProxySelector> proxy() { return Optional.empty(); }
        @Override public Optional<Authenticator> authenticator() { return Optional.empty(); }
        @Override public Optional<Executor> executor() { return Optional.empty(); }
        @Override public Redirect followRedirects() { return Redirect.NEVER; }
        @Override public Version version() { return Version.HTTP_1_1; }
        @Override public SSLContext sslContext() { throw new UnsupportedOperationException(); }
        @Override public SSLParameters sslParameters() { throw new UnsupportedOperationException(); }
    }
}
