import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

public final class HttpbinApi {
    public HttpbinApi(Map<String, String> variables) {
        this(HttpClient.newHttpClient(), Map.copyOf(variables));
    }

    public HttpbinApi(HttpClient client, Map<String, String> variables) {
        this.client = Objects.requireNonNull(client);
        this.variables = Map.copyOf(variables);
        this.searchUri = URI.create(variable("baseUrl") + "/get");
        this.submitEventUri = URI.create(variable("baseUrl") + "/anything/events");
        this.readWithDelayUri = URI.create(variable("baseUrl") + "/delay/0.025");
        this.searchDefaultRequest = new FastRequest(searchUri, "GET", SEARCH_HEADERS, FastRequest.NO_BODY);
        this.readWithDelayRequest = new FastRequest(readWithDelayUri, "GET", SEARCH_HEADERS, FastRequest.NO_BODY);
    }

    public record SearchRequest(String query, String page) {}

    public record SearchResponse(Args args) {
        public record Args(List<String> page, List<String> query) {}
    }

    public SearchResponse search(SearchRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return search(arguments.query(), arguments.page());
    }

    public CompletableFuture<SearchResponse> searchAsync(SearchRequest arguments) {
        Objects.requireNonNull(arguments);
        return searchAsync(arguments.query(), arguments.page());
    }

    public record SubmitEventRequest(String event, String message) {}

    public record SubmitEventResponse(String method, Json json) {
        public record Json(String event, String message) {}
    }

    public SubmitEventResponse submitEvent(SubmitEventRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return submitEvent(arguments.event(), arguments.message());
    }

    public CompletableFuture<SubmitEventResponse> submitEventAsync(SubmitEventRequest arguments) {
        Objects.requireNonNull(arguments);
        return submitEventAsync(arguments.event(), arguments.message());
    }

    public record ReadWithDelayRequest() {}

    public record ReadWithDelayResponse(String url) {}

    public ReadWithDelayResponse readWithDelay(ReadWithDelayRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return readWithDelay();
    }

    public CompletableFuture<ReadWithDelayResponse> readWithDelayAsync(ReadWithDelayRequest arguments) {
        Objects.requireNonNull(arguments);
        return readWithDelayAsync();
    }

    // Internal implementation

    private final HttpClient client;
    private final Map<String, String> variables;

    private static final HttpHeaders SEARCH_HEADERS = headersOf("Accept", "application/json");

    private final URI searchUri;

    private final HttpRequest searchDefaultRequest;

    private static final HttpHeaders SUBMIT_EVENT_HEADERS = headersOf("Accept", "application/json", "Content-Type", "application/json");

    private final URI submitEventUri;

    private final URI readWithDelayUri;

    private final HttpRequest readWithDelayRequest;

    private SearchResponse search(String query, String page) throws IOException, InterruptedException {
        return _parseSearch(client.send(_buildSearch(query, page), SearchResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<SearchResponse> searchAsync(String query, String page) {
        return client.sendAsync(_buildSearch(query, page), SearchResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseSearch(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildSearch(String query, String page) {
        if (query == null && page == null) return searchDefaultRequest;
        String _base = searchUri.toString();
        int _baseLen = _base.length();
        StringBuilder _url = new StringBuilder(_baseLen + 29 + (query != null ? query.length() << 1 : 0) + (page != null ? page.length() << 1 : 0)).append(_base);
        if (query != null) {
            _url.append("?query=");
            appendQueryValue(_url, query);
        }
        if (page != null) {
            _url.append(_url.length() == _baseLen ? "?page=" : "&page=");
            appendQueryValue(_url, page);
        }
        URI _reqUri = _url.length() == _baseLen ? searchUri : URI.create(_url.toString());
        return new FastRequest(_reqUri, "GET", SEARCH_HEADERS, FastRequest.NO_BODY);
    }

    private static SearchResponse _parseSearch(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof SearchResponse _r) return _r;
        if (_body instanceof ParseFailure _f) {
            throw new IOException("Invalid JSON response", _f.error());
        }
        byte[] _bytes;
        if (_body instanceof byte[] _b) {
            _bytes = _b;
        } else if (_body instanceof String _s) {
            _bytes = _s.getBytes(StandardCharsets.UTF_8);
        } else {
            throw new IOException("Invalid JSON response");
        }
        try {
            var _json = new ResponseJson(_bytes);
            var _result = SearchResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private SubmitEventResponse submitEvent(String event, String message) throws IOException, InterruptedException {
        return _parseSubmitEvent(client.send(_buildSubmitEvent(event, message), SubmitEventResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<SubmitEventResponse> submitEventAsync(String event, String message) {
        return client.sendAsync(_buildSubmitEvent(event, message), SubmitEventResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseSubmitEvent(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildSubmitEvent(String event, String message) {
        JsonBuffer _jbuf = new JsonBuffer(90);
        _jbuf.appendAscii("{\"event\":");
        _jbuf.appendJsonString(event);
        _jbuf.appendAscii(",\"message\":");
        _jbuf.appendJsonString(message);
        _jbuf.appendAscii("}");
        return new FastRequest(submitEventUri, "POST", SUBMIT_EVENT_HEADERS, _jbuf.toPublisher());
    }

    private static SubmitEventResponse _parseSubmitEvent(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof SubmitEventResponse _r) return _r;
        if (_body instanceof ParseFailure _f) {
            throw new IOException("Invalid JSON response", _f.error());
        }
        byte[] _bytes;
        if (_body instanceof byte[] _b) {
            _bytes = _b;
        } else if (_body instanceof String _s) {
            _bytes = _s.getBytes(StandardCharsets.UTF_8);
        } else {
            throw new IOException("Invalid JSON response");
        }
        try {
            var _json = new ResponseJson(_bytes);
            var _result = SubmitEventResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private ReadWithDelayResponse readWithDelay() throws IOException, InterruptedException {
        return _parseReadWithDelay(client.send(_buildReadWithDelay(), ReadWithDelayResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<ReadWithDelayResponse> readWithDelayAsync() {
        return client.sendAsync(_buildReadWithDelay(), ReadWithDelayResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseReadWithDelay(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildReadWithDelay() {
        return readWithDelayRequest;
    }

    private static ReadWithDelayResponse _parseReadWithDelay(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof ReadWithDelayResponse _r) return _r;
        if (_body instanceof ParseFailure _f) {
            throw new IOException("Invalid JSON response", _f.error());
        }
        byte[] _bytes;
        if (_body instanceof byte[] _b) {
            _bytes = _b;
        } else if (_body instanceof String _s) {
            _bytes = _s.getBytes(StandardCharsets.UTF_8);
        } else {
            throw new IOException("Invalid JSON response");
        }
        try {
            var _json = new ResponseJson(_bytes);
            var _result = ReadWithDelayResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private static final class SearchResponseCodec {
        private static final byte[] KEY_0 = "\"args\":".getBytes(StandardCharsets.US_ASCII);
        private static final HttpResponse.BodyHandler<Object> BODY_HANDLER =
                info -> info.statusCode() >= 200 && info.statusCode() < 300
                        ? new BodySub(info.headers())
                        : HttpResponse.BodySubscribers.replacing(null);
        private static final class BodySub extends JsonBodySubscriber {
            BodySub(HttpHeaders headers) {
                super(headers);
            }
            @Override
            public void onComplete() {
                try {
                    var json = toJson();
                    var parsed = readJson(json);
                    json.finish();
                    complete(parsed);
                } catch (IllegalArgumentException | ArithmeticException e) {
                    complete(new ParseFailure(e));
                } catch (Throwable t) {
                    completeExceptionally(t);
                }
            }
        }
        private static SearchResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static SearchResponse readJsonBody(ResponseJson json) {
            SearchResponse.Args field0 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.take('{') ? SearchResponseArgsCodec.readJsonBody(json) : json.<SearchResponse.Args>expectNull();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0);
            }
            return new SearchResponse(field0);
        }
        private static SearchResponse readJsonUnordered(ResponseJson json, SearchResponse.Args field0) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3002589 -> {
                        if (json.keyEqualsToken(KEY_0, "args")) {
                            field0 = json.take('{') ? SearchResponseArgsCodec.readJsonBody(json) : json.<SearchResponse.Args>expectNull();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new SearchResponse(field0);
        }
    }

    private static final class SearchResponseArgsCodec {
        private static final byte[] KEY_0 = "\"page\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"query\":".getBytes(StandardCharsets.US_ASCII);
        private static SearchResponse.Args readJsonBody(ResponseJson json) {
            List<String> field0 = null;
            List<String> field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = readList0(json);
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = readList1(json);
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new SearchResponse.Args(field0, field1);
        }
        private static SearchResponse.Args readJsonUnordered(ResponseJson json, List<String> field0, List<String> field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3433103 -> {
                        if (json.keyEqualsToken(KEY_0, "page")) {
                            field0 = readList0(json);
                            continue;
                        }
                    }
                    case 107944136 -> {
                        if (json.keyEqualsToken(KEY_1, "query")) {
                            field1 = readList1(json);
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new SearchResponse.Args(field0, field1);
        }
        private static List<String> readList0(ResponseJson json) {
            if (!json.take('[')) return json.<List<String>>expectNull();
            if (json.take(']')) return List.of();
            int firstStart = json.position;
            String first = json.nullableString();
            if (!json.more(']')) return Collections.singletonList(first);
            int itemBytes = Math.max(2, json.position - firstStart);
            int est = Math.min(512, Math.max(4, (json.remaining() / itemBytes) + 4));
            var list = new ArrayList<String>(est);
            list.add(first);
            do {
                list.add(json.nullableString());
            } while (json.more(']'));
            return list;
        }
        private static List<String> readList1(ResponseJson json) {
            if (!json.take('[')) return json.<List<String>>expectNull();
            if (json.take(']')) return List.of();
            int firstStart = json.position;
            String first = json.nullableString();
            if (!json.more(']')) return Collections.singletonList(first);
            int itemBytes = Math.max(2, json.position - firstStart);
            int est = Math.min(512, Math.max(4, (json.remaining() / itemBytes) + 4));
            var list = new ArrayList<String>(est);
            list.add(first);
            do {
                list.add(json.nullableString());
            } while (json.more(']'));
            return list;
        }
    }

    private static final class SubmitEventResponseCodec {
        private static final byte[] KEY_0 = "\"method\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"json\":".getBytes(StandardCharsets.US_ASCII);
        private static final HttpResponse.BodyHandler<Object> BODY_HANDLER =
                info -> info.statusCode() >= 200 && info.statusCode() < 300
                        ? new BodySub(info.headers())
                        : HttpResponse.BodySubscribers.replacing(null);
        private static final class BodySub extends JsonBodySubscriber {
            BodySub(HttpHeaders headers) {
                super(headers);
            }
            @Override
            public void onComplete() {
                try {
                    var json = toJson();
                    var parsed = readJson(json);
                    json.finish();
                    complete(parsed);
                } catch (IllegalArgumentException | ArithmeticException e) {
                    complete(new ParseFailure(e));
                } catch (Throwable t) {
                    completeExceptionally(t);
                }
            }
        }
        private static SubmitEventResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static SubmitEventResponse readJsonBody(ResponseJson json) {
            String field0 = null;
            SubmitEventResponse.Json field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableString();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.take('{') ? SubmitEventResponseJsonCodec.readJsonBody(json) : json.<SubmitEventResponse.Json>expectNull();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new SubmitEventResponse(field0, field1);
        }
        private static SubmitEventResponse readJsonUnordered(ResponseJson json, String field0, SubmitEventResponse.Json field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case -1077554975 -> {
                        if (json.keyEqualsToken(KEY_0, "method")) {
                            field0 = json.nullableString();
                            continue;
                        }
                    }
                    case 3271912 -> {
                        if (json.keyEqualsToken(KEY_1, "json")) {
                            field1 = json.take('{') ? SubmitEventResponseJsonCodec.readJsonBody(json) : json.<SubmitEventResponse.Json>expectNull();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new SubmitEventResponse(field0, field1);
        }
    }

    private static final class SubmitEventResponseJsonCodec {
        private static final byte[] KEY_0 = "\"event\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"message\":".getBytes(StandardCharsets.US_ASCII);
        private static SubmitEventResponse.Json readJsonBody(ResponseJson json) {
            String field0 = null;
            String field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableString();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.nullableString();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new SubmitEventResponse.Json(field0, field1);
        }
        private static SubmitEventResponse.Json readJsonUnordered(ResponseJson json, String field0, String field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 96891546 -> {
                        if (json.keyEqualsToken(KEY_0, "event")) {
                            field0 = json.nullableString();
                            continue;
                        }
                    }
                    case 954925063 -> {
                        if (json.keyEqualsToken(KEY_1, "message")) {
                            field1 = json.nullableString();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new SubmitEventResponse.Json(field0, field1);
        }
    }

    private static final class ReadWithDelayResponseCodec {
        private static final byte[] KEY_0 = "\"url\":".getBytes(StandardCharsets.US_ASCII);
        private static final HttpResponse.BodyHandler<Object> BODY_HANDLER =
                info -> info.statusCode() >= 200 && info.statusCode() < 300
                        ? new BodySub(info.headers())
                        : HttpResponse.BodySubscribers.replacing(null);
        private static final class BodySub extends JsonBodySubscriber {
            BodySub(HttpHeaders headers) {
                super(headers);
            }
            @Override
            public void onComplete() {
                try {
                    var json = toJson();
                    var parsed = readJson(json);
                    json.finish();
                    complete(parsed);
                } catch (IllegalArgumentException | ArithmeticException e) {
                    complete(new ParseFailure(e));
                } catch (Throwable t) {
                    completeExceptionally(t);
                }
            }
        }
        private static ReadWithDelayResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static ReadWithDelayResponse readJsonBody(ResponseJson json) {
            String field0 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableString();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0);
            }
            return new ReadWithDelayResponse(field0);
        }
        private static ReadWithDelayResponse readJsonUnordered(ResponseJson json, String field0) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 116079 -> {
                        if (json.keyEqualsToken(KEY_0, "url")) {
                            field0 = json.nullableString();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new ReadWithDelayResponse(field0);
        }
    }

    private static final class FastRequest extends HttpRequest {
        static final Optional<BodyPublisher> NO_BODY = Optional.of(BodyPublishers.noBody());
        private final URI uri;
        private final String method;
        private final HttpHeaders headers;
        private final Optional<BodyPublisher> body;

        FastRequest(URI uri, String method, HttpHeaders headers, Optional<BodyPublisher> body) {
            this.uri = uri;
            this.method = method;
            this.headers = headers;
            this.body = body;
        }

        @Override public Optional<BodyPublisher> bodyPublisher() { return body; }
        @Override public String method() { return method; }
        @Override public Optional<Duration> timeout() { return Optional.empty(); }
        @Override public boolean expectContinue() { return false; }
        @Override public URI uri() { return uri; }
        @Override public Optional<HttpClient.Version> version() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return headers; }
    }

    private static HttpHeaders headersOf(String... pairs) {
        var map = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < pairs.length; i += 2) {
            map.computeIfAbsent(pairs[i], ignored -> new ArrayList<>(1)).add(pairs[i + 1]);
        }
        return HttpHeaders.of(map, (k, v) -> true);
    }

    private record ParseFailure(RuntimeException error) {}

    private abstract static class JsonBodySubscriber extends CompletableFuture<Object>
            implements HttpResponse.BodySubscriber<Object> {
        private static final byte[] EMPTY = new byte[0];
        private final HttpHeaders headers;
        private Flow.Subscription subscription;
        private ByteBuffer single;
        private byte[] buf;
        private int len;

        JsonBodySubscriber(HttpHeaders headers) {
            this.headers = headers;
        }

        @Override
        public final CompletionStage<Object> getBody() {
            return this;
        }

        @Override
        public final void onSubscribe(Flow.Subscription sub) {
            Objects.requireNonNull(sub);
            if (this.subscription != null) {
                sub.cancel();
                return;
            }
            this.subscription = sub;
            sub.request(Long.MAX_VALUE);
        }

        @Override
        public final void onNext(List<ByteBuffer> items) {
            int size = items.size();
            for (int i = 0; i < size; i++) {
                ByteBuffer bb = items.get(i);
                int rem = bb.remaining();
                if (rem == 0) continue;
                if (buf == null && single == null && bb.hasArray()) {
                    single = bb;
                    continue;
                }
                if (!appendSafe(items, i, bb, rem)) return;
            }
        }

        private boolean appendSafe(List<ByteBuffer> items, int idx, ByteBuffer bb, int rem) {
            try {
                append(items, idx, bb, rem);
                return true;
            } catch (RuntimeException ex) {
                single = null;
                buf = null;
                Flow.Subscription sub = subscription;
                if (sub != null) sub.cancel();
                complete(new ParseFailure(ex));
                return false;
            }
        }

        private void append(List<ByteBuffer> items, int idx, ByteBuffer bb, int rem) {
            if (buf == null) {
                int singleRem = single != null ? single.remaining() : 0;
                long batchRem = (long) singleRem + rem;
                for (int j = idx + 1, n = items.size(); j < n; j++) {
                    batchRem += items.get(j).remaining();
                }
                if (batchRem > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("Response too large");
                }
                int initial = Math.max(256, (int) batchRem);
                long cl = contentLength(headers);
                if (cl > initial && cl <= 16_777_216L) {
                    initial = (int) cl;
                }
                buf = new byte[initial];
                if (single != null) {
                    single.get(buf, 0, singleRem);
                    len = singleRem;
                    single = null;
                }
            } else {
                int required = len + rem;
                if (Integer.compareUnsigned(required, buf.length) > 0) {
                    if (required < 0) throw new IllegalArgumentException("Response too large");
                    int doubled = buf.length >= (Integer.MAX_VALUE >> 1) ? Integer.MAX_VALUE : buf.length << 1;
                    buf = Arrays.copyOf(buf, Math.max(doubled, required));
                }
            }
            bb.get(buf, len, rem);
            len += rem;
        }

        private static long contentLength(HttpHeaders headers) {
            if (headers == null) return -1L;
            String raw = headers.firstValue("content-length").orElse(null);
            if (raw == null) return -1L;
            int start = 0;
            int end = raw.length();
            while (start < end && raw.charAt(start) <= ' ') start++;
            while (end > start && raw.charAt(end - 1) <= ' ') end--;
            if (start == end || end - start > 18) return -1L;
            long val = 0;
            for (int i = start; i < end; i++) {
                int d = raw.charAt(i) - '0';
                if (d < 0 || d > 9) return -1L;
                val = val * 10 + d;
            }
            return val;
        }

        @Override
        public final void onError(Throwable throwable) {
            Objects.requireNonNull(throwable);
            single = null;
            buf = null;
            completeExceptionally(throwable);
        }

        final ResponseJson toJson() {
            byte[] b = buf;
            if (b != null) {
                buf = null;
                return new ResponseJson(b, 0, len);
            }
            ByteBuffer s = single;
            if (s != null) {
                single = null;
                int start = s.arrayOffset() + s.position();
                return new ResponseJson(s.array(), start, start + s.remaining());
            }
            return new ResponseJson(EMPTY, 0, 0);
        }
    }

    private static final class ResponseJson {
        private int keyStart;
        private int keyLength;
        private String escapedKey;
        private int skipDepth;
        final byte[] input;
        final int limit;
        int position;
    
        ResponseJson(byte[] input) {
            this(input, 0, input.length);
        }
    
        ResponseJson(byte[] input, int start, int limit) {
            this.input = input;
            int clampedLimit = Math.max(0, Math.min(limit, input.length));
            this.position = Math.max(0, Math.min(start, clampedLimit));
            this.limit = clampedLimit;
        }
    
        int remaining() {
            return limit - position;
        }
    
        private static int skipWs(byte[] in, int pos, int len) {
            while (pos < len) {
                byte b = in[pos];
                if (b == ' ') {
                    pos++;
                    while (pos < len && in[pos] == ' ') pos++;
                } else if (b == '\n' || b == '\r' || b == '\t') {
                    pos++;
                } else {
                    break;
                }
            }
            return pos;
        }
    
        boolean matchKey(byte[] tok) {
            byte[] in = input;
            int pos = position;
            int len = Math.min(limit, in.length);
            if (pos < len && in[pos] == ' ') pos++;
            int tlen = tok.length;
            if (pos + tlen <= len) {
                if (Arrays.equals(in, pos, pos + tlen, tok, 0, tlen)) {
                    position = pos + tlen;
                    return true;
                }
                if (in[pos] == '"' && (in[pos + tlen - 1] & 0xFF) > ' ') {
                    position = pos;
                    return false;
                }
            }
            return matchKeySlow(tok);
        }
    
        private boolean matchKeySlow(byte[] tok) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = skipWs(in, position, len);
            position = pos;
            int qlen = tok.length - 1;
            if (pos + qlen <= len && Arrays.equals(in, pos, pos + qlen, tok, 0, qlen)) {
                int after = pos + qlen;
                if (after < len && in[after] == ':') {
                    position = after + 1;
                    return true;
                }
                after = skipWs(in, after, len);
                if (after < len && in[after] == ':') {
                    position = after + 1;
                    return true;
                }
                position = after;
                throw invalid();
            }
            return false;
        }
    
        Object keyword(String token, Object value) {
            int tlen = token.length();
            int pos = position;
            byte[] in = input;
            int len = Math.min(limit, in.length);
            if (pos + tlen > len) throw invalid();
            for (int i = 0; i < tlen; i++) {
                if (in[pos + i] != (byte) token.charAt(i)) throw invalid();
            }
            position = pos + tlen;
            return value;
        }
    
        <T> T expectNull() {
            whitespace();
            keyword("null", null);
            return null;
        }
    
        private void integerPart() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len && in[pos] == '-') pos++;
            if (pos < len && in[pos] == '0') {
                position = pos + 1;
            } else {
                position = pos;
                digits();
            }
        }
    
        private void digits() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            int start = pos;
            while (pos < len) {
                byte c = in[pos];
                if (c < '0' || c > '9') break;
                pos++;
            }
            position = pos;
            if (pos == start) throw invalid();
        }
    
        private boolean numberSuffix() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            int start = pos;
            if (pos < len && in[pos] == '.') {
                position = pos + 1;
                digits();
                pos = position;
            }
            if (pos < len && (in[pos] == 'e' || in[pos] == 'E')) {
                pos++;
                if (pos < len && (in[pos] == '+' || in[pos] == '-')) pos++;
                position = pos;
                digits();
                pos = position;
            }
            return pos != start;
        }
    
        java.math.BigDecimal number() {
            int start = position;
            integerPart();
            numberSuffix();
            return new java.math.BigDecimal(
                    new String(input, start, position - start, StandardCharsets.ISO_8859_1));
        }
    
        Long nullableLong() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte c = in[pos];
                if (c == ' ' && ++pos < len) c = in[pos];
                boolean neg = c == '-';
                if (neg) {
                    if (++pos == len) return nullableLongSlow();
                    c = in[pos];
                }
                if (c >= '1' && c <= '9') {
                    long value = c - '0';
                    int first = pos++;
                    while (pos < len) {
                        int d = in[pos] - '0';
                        if (d < 0 || d > 9) break;
                        value = value * 10 + d;
                        pos++;
                    }
                    if (pos == len || (in[pos] != '.' && in[pos] != 'e' && in[pos] != 'E')) {
                        if (pos - first <= 18) {
                            position = pos;
                            return neg ? -value : value;
                        }
                    }
                } else if (c == '0' && (pos + 1 == len
                                        || (in[pos + 1] != '.' && in[pos + 1] != 'e' && in[pos + 1] != 'E'
                                            && (in[pos + 1] < '0' || in[pos + 1] > '9')))) {
                    position = pos + 1;
                    return 0L;
                }
            }
            return nullableLongSlow();
        }
    
        private Long nullableLongSlow() {
            whitespace();
            byte[] in = input;
            int len = Math.min(limit, in.length);
            if (position < len && in[position] == 'n') {
                keyword("null", null);
                return null;
            }
            int start = position;
            int pos = start;
            boolean negative = pos < len && in[pos] == '-';
            if (negative) pos++;
            int first = pos;
            long value = 0;
            if (pos < len && in[pos] == '0') {
                pos++;
            } else {
                while (pos < len) {
                    int digit = in[pos] - '0';
                    if (digit < 0 || digit > 9) break;
                    value = value * 10 + digit;
                    pos++;
                }
                if (pos == first) { position = pos; throw invalid(); }
            }
            position = pos;
            if (numberSuffix()) {
                return new java.math.BigDecimal(
                        new String(in, start, position - start, StandardCharsets.ISO_8859_1)).longValueExact();
            }
            if (pos - first > 18) {
                return Long.parseLong(new String(in, start, pos - start, StandardCharsets.ISO_8859_1));
            }
            return negative ? -value : value;
        }
    
        int nextKeyHash() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len && in[pos] == ' ') pos++;
            if (pos >= len || in[pos] != '"') {
                expect('"');
                pos = position;
            } else {
                pos++;
            }
            int start = pos;
            keyStart = start;
            escapedKey = null;
            int hash = 0;
            while (pos < len) {
                byte b = in[pos++];
                if (b == '"') {
                    keyLength = pos - start - 1;
                    if (pos < len && in[pos] == ':') {
                        position = pos + 1;
                    } else {
                        position = pos;
                        expect(':');
                    }
                    return hash;
                }
                if (b < ' ' || b == '\\') {
                    if (b >= 0 && b < ' ') { position = pos; throw invalid(); }
                    position = start - 1;
                    escapedKey = string();
                    expect(':');
                    return escapedKey.hashCode();
                }
                hash = 31 * hash + b;
            }
            position = pos;
            throw invalid();
        }
    
        boolean keyEqualsToken(byte[] tok, String expected) {
            if (escapedKey != null) return escapedKey.equals(expected);
            int klen = tok.length - 3;
            return keyLength == klen
                   && Arrays.equals(input, keyStart, keyStart + klen, tok, 1, 1 + klen);
        }
    
        boolean keyEquals(byte[] expectedBytes, String expected) {
            if (escapedKey != null) return escapedKey.equals(expected);
            int len = expectedBytes.length;
            return keyLength == len
                   && Arrays.equals(input, keyStart, keyStart + len, expectedBytes, 0, len);
        }
    
        String nullableString() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte c = in[pos];
                if (c == ' ' && ++pos < len) c = in[pos];
                if (c == '"') return readStringBody(pos + 1);
                if (c == 'n') { position = pos; return (String) keyword("null", null); }
            }
            return nullableStringSlow();
        }
    
        private String nullableStringSlow() {
            whitespace();
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte c = in[pos];
                if (c == '"') return readStringBody(pos + 1);
                if (c == 'n') return (String) keyword("null", null);
            }
            throw invalid();
        }
    
        String string() {
            expect('"');
            return readStringBody(position);
        }
    
        private String readStringBody(int pos) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int start = pos;
            int or = 0;
            while (pos < len) {
                byte b = in[pos++];
                if (b == '"') {
                    position = pos;
                    int n = pos - 1 - start;
                    if (n == 0) return "";
                    return new String(in, start, n, or >= 0 ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8);
                }
                if (b == '\\') {
                    return readStringEscaped(start, pos, or);
                }
                if ((b & 0xFF) < ' ') { position = pos; throw invalid(); }
                or |= b;
            }
            position = pos;
            throw invalid();
        }
    
        private String readStringEscaped(int start, int pos, int or) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            var decoded = new StringBuilder();
            while (true) {
                int n = pos - 1 - start;
                if (n > 0) {
                    decoded.append(new String(in, start, n, or >= 0 ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8));
                }
                position = pos;
                decoded.append(escape());
                pos = position;
                start = pos;
                or = 0;
                boolean foundEscape = false;
                while (pos < len) {
                    byte b = in[pos++];
                    if (b == '"') {
                        position = pos;
                        int rem = pos - 1 - start;
                        if (rem > 0) {
                            decoded.append(new String(in, start, rem, or >= 0 ? StandardCharsets.ISO_8859_1 : StandardCharsets.UTF_8));
                        }
                        return decoded.toString();
                    }
                    if (b == '\\') {
                        foundEscape = true;
                        break;
                    }
                    if ((b & 0xFF) < ' ') { position = pos; throw invalid(); }
                    or |= b;
                }
                if (!foundEscape) {
                    position = pos;
                    throw invalid();
                }
            }
        }
    
        private void skipString() {
            expect('"');
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            while (pos < len) {
                byte b = in[pos++];
                if (b == '"') {
                    position = pos;
                    return;
                }
                if (b == '\\') {
                    position = pos;
                    escape();
                    pos = position;
                    continue;
                }
                if ((b & 0xFF) < ' ') { position = pos; throw invalid(); }
            }
            position = pos;
            throw invalid();
        }
    
        private char escape() {
            byte[] in = input;
            if (position >= Math.min(limit, in.length)) throw invalid();
            return switch (in[position++]) {
                case '"', '\\', '/' -> (char) in[position - 1];
                case 'b' -> '\b';
                case 'f' -> '\f';
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'u' -> unicode();
                default -> throw invalid();
            };
        }
    
        private char unicode() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int value = 0;
            for (int i = 0; i < 4; i++) {
                if (position >= len) throw invalid();
                byte b = in[position++];
                int hex = b >= '0' && b <= '9' ? b - '0'
                        : b >= 'a' && b <= 'f' ? b - 'a' + 10
                        : b >= 'A' && b <= 'F' ? b - 'A' + 10 : -1;
                if (hex < 0) throw invalid();
                value = (value << 4) | hex;
            }
            return (char) value;
        }
    
        void whitespace() {
            byte[] in = input;
            position = skipWs(in, position, Math.min(limit, in.length));
        }
    
        boolean take(char c) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte cur = in[pos];
                if (cur == (byte) c) {
                    position = pos + 1;
                    return true;
                }
                if (cur == ' ' && pos + 1 < len && in[pos + 1] == (byte) c) {
                    position = pos + 2;
                    return true;
                }
            }
            return takeSlow(c);
        }
    
        private boolean takeSlow(char c) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = skipWs(in, position, len);
            position = pos;
            if (pos < len && in[pos] == (byte) c) {
                position = pos + 1;
                return true;
            }
            return false;
        }
    
        void expect(char c) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte cur = in[pos];
                if (cur == (byte) c) {
                    position = pos + 1;
                    return;
                }
                if (cur == ' ' && pos + 1 < len && in[pos + 1] == (byte) c) {
                    position = pos + 2;
                    return;
                }
            }
            expectSlow(c);
        }
    
        private void expectSlow(char c) {
            if (!takeSlow(c)) throw invalid();
        }
    
        boolean more(char end) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte c = in[pos];
                if (c == ' ' && ++pos < len) c = in[pos];
                if (c == ',') { position = pos + 1; return true; }
                if (c == (byte) end) { position = pos + 1; return false; }
            }
            return moreSlow(end);
        }
    
        private boolean moreSlow(char end) {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = skipWs(in, position, len);
            if (pos >= len) { position = pos; throw invalid(); }
            byte c = in[pos];
            if (c == ',') { position = pos + 1; return true; }
            if (c == (byte) end) { position = pos + 1; return false; }
            position = pos;
            throw invalid();
        }
    
        IllegalArgumentException invalid() {
            return new IllegalArgumentException("Invalid JSON at byte " + position);
        }
    
        Boolean nullableBool() {
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte c = in[pos];
                if (c == ' ' && ++pos < len) c = in[pos];
                if (c == 't' && pos + 4 <= len && in[pos + 1] == 'r'
                    && in[pos + 2] == 'u' && in[pos + 3] == 'e') {
                    position = pos + 4;
                    return Boolean.TRUE;
                }
                if (c == 'f' && pos + 5 <= len && in[pos + 1] == 'a'
                    && in[pos + 2] == 'l' && in[pos + 3] == 's' && in[pos + 4] == 'e') {
                    position = pos + 5;
                    return Boolean.FALSE;
                }
            }
            return nullableBoolSlow();
        }
    
        private Boolean nullableBoolSlow() {
            whitespace();
            byte[] in = input;
            int len = Math.min(limit, in.length);
            int pos = position;
            if (pos < len) {
                byte c = in[pos];
                if (c == 't') return (Boolean) keyword("true", Boolean.TRUE);
                if (c == 'f') return (Boolean) keyword("false", Boolean.FALSE);
                if (c == 'n') return (Boolean) keyword("null", null);
            }
            throw invalid();
        }
    
        java.math.BigDecimal nullableDecimal() {
            whitespace();
            byte[] in = input;
            if (position < Math.min(limit, in.length) && in[position] == 'n') {
                keyword("null", null);
                return null;
            }
            return number();
        }
    
        String nullableRaw() {
            whitespace();
            byte[] in = input;
            if (position < Math.min(limit, in.length) && in[position] == 'n') {
                keyword("null", null);
                return null;
            }
            int start = position;
            skipValue();
            return new String(in, start, position - start, StandardCharsets.UTF_8);
        }
    
        void skipValue() {
            whitespace();
            byte[] in = input;
            if (position >= Math.min(limit, in.length)) throw invalid();
            switch (in[position]) {
                case '{' -> {
                    if (++skipDepth > 512) throw invalid();
                    position++;
                    if (!take('}')) {
                        do {
                            skipString();
                            expect(':');
                            skipValue();
                        } while (more('}'));
                    }
                    skipDepth--;
                }
                case '[' -> {
                    if (++skipDepth > 512) throw invalid();
                    position++;
                    if (!take(']')) {
                        do {
                            skipValue();
                        } while (more(']'));
                    }
                    skipDepth--;
                }
                case '"' -> skipString();
                case 't' -> keyword("true", Boolean.TRUE);
                case 'f' -> keyword("false", Boolean.FALSE);
                case 'n' -> keyword("null", null);
                default -> {
                    integerPart();
                    numberSuffix();
                }
            }
        }
    
        void finish() {
            whitespace();
            if (position != limit) throw invalid();
        }
    }

    private static final long SAFE_LO = (0x3FFL << '0') | (1L << '-') | (1L << '.') | (1L << '*');
    private static final long SAFE_HI = (0x3FFFFFFL << ('A' - 64))
            | (0x3FFFFFFL << ('a' - 64)) | (1L << ('_' - 64));

    private static boolean isUrlSafe(char c) {
        return c < 64 ? ((SAFE_LO >>> c) & 1L) != 0
                : c < 128 && ((SAFE_HI >>> (c - 64)) & 1L) != 0;
    }

    private static final class JsonBuffer {
        private static final byte[] HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
        private byte[] buf;
        private int len;

        JsonBuffer(int capacity) {
            this.buf = new byte[Math.max(32, capacity)];
        }

        void appendByte(int b) {
            if (len == buf.length) ensure(1);
            buf[len++] = (byte) b;
        }

        void appendAscii(String s) {
            int n = s.length();
            ensure(n);
            byte[] b = buf;
            int p = len;
            for (int i = 0; i < n; i++) {
                b[p++] = (byte) s.charAt(i);
            }
            len = p;
        }

        void appendUtf8(String s) {
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            ensure(bytes.length);
            System.arraycopy(bytes, 0, buf, len, bytes.length);
            len += bytes.length;
        }

        void appendJsonRaw(String value) {
            if (value == null) {
                appendAscii("null");
            } else {
                appendUtf8(value);
            }
        }

        void appendJsonString(String value) {
            if (value == null) {
                appendAscii("null");
                return;
            }
            ensure(value.length() + 2);
            buf[len++] = '"';
            appendJsonStringContent(value);
            appendByte('"');
        }

        void appendJsonStringContent(String value) {
            int n = value.length();
            ensure(n);
            byte[] b = buf;
            int p = len;
            int cap = b.length;
            for (int i = 0; i < n; i++) {
                char c = value.charAt(i);
                if (c >= 0x20 && c < 0x7F && c != '"' && c != '\\') {
                    if (p == cap) { len = p; ensure(n - i); b = buf; cap = b.length; }
                    b[p++] = (byte) c;
                } else {
                    len = p;
                    i = appendJsonEscapedOrUtf8(value, n, i, c);
                    p = len;
                    b = buf;
                    cap = b.length;
                }
            }
            len = p;
        }

        private int appendJsonEscapedOrUtf8(String value, int n, int i, char c) {
            int rem = n - i;
            if (c == '"' || c == '\\') {
                ensure(rem + 1);
                buf[len++] = '\\';
                buf[len++] = (byte) c;
            } else if (c == '\n') {
                ensure(rem + 1);
                buf[len++] = '\\';
                buf[len++] = 'n';
            } else if (c == '\r') {
                ensure(rem + 1);
                buf[len++] = '\\';
                buf[len++] = 'r';
            } else if (c == '\t') {
                ensure(rem + 1);
                buf[len++] = '\\';
                buf[len++] = 't';
            } else if (c == '\b') {
                ensure(rem + 1);
                buf[len++] = '\\';
                buf[len++] = 'b';
            } else if (c == '\f') {
                ensure(rem + 1);
                buf[len++] = '\\';
                buf[len++] = 'f';
            } else if (c < 0x20) {
                ensure(rem + 5);
                buf[len++] = '\\';
                buf[len++] = 'u';
                buf[len++] = '0';
                buf[len++] = '0';
                buf[len++] = HEX[(c >> 4) & 15];
                buf[len++] = HEX[c & 15];
            } else {
                int cp = value.codePointAt(i);
                if (Character.isSupplementaryCodePoint(cp)) {
                    ensure(rem + 2);
                    buf[len++] = (byte) (0xf0 | (cp >> 18));
                    buf[len++] = (byte) (0x80 | ((cp >> 12) & 63));
                    buf[len++] = (byte) (0x80 | ((cp >> 6) & 63));
                    buf[len++] = (byte) (0x80 | (cp & 63));
                    return i + 1;
                } else if (Character.isSurrogate(c)) {
                    ensure(rem);
                    buf[len++] = '?';
                } else if (cp >= 0x800) {
                    ensure(rem + 2);
                    buf[len++] = (byte) (0xe0 | (cp >> 12));
                    buf[len++] = (byte) (0x80 | ((cp >> 6) & 63));
                    buf[len++] = (byte) (0x80 | (cp & 63));
                } else {
                    ensure(rem + 1);
                    buf[len++] = (byte) (0xc0 | (cp >> 6));
                    buf[len++] = (byte) (0x80 | (cp & 63));
                }
            }
            return i;
        }

        private void ensure(int extra) {
            int required = len + extra;
            if (Integer.compareUnsigned(required, buf.length) > 0) {
                if (required < 0) throw new IllegalArgumentException("JSON payload too large");
                int doubled = buf.length >= (Integer.MAX_VALUE >> 1) ? Integer.MAX_VALUE : buf.length << 1;
                buf = Arrays.copyOf(buf, Math.max(doubled, required));
            }
        }

        Optional<HttpRequest.BodyPublisher> toPublisher() {
            return Optional.of(HttpRequest.BodyPublishers.ofByteArray(buf, 0, len));
        }
    }

    private static final char[] HEX_CHARS = "0123456789ABCDEF".toCharArray();

    private static String buildQueryUrl(String prefix, String value) {
        int n = value.length();
        for (int i = 0; i < n; i++) {
            if (!isUrlSafe(value.charAt(i))) {
                var out = new StringBuilder(prefix.length() + (n << 1) + 16).append(prefix);
                if (i > 0) out.append(value, 0, i);
                appendQueryFrom(out, value, i, prefix.length());
                return out.toString();
            }
        }
        return prefix + value;
    }

    private static String buildQueryUrl(String prefix, String value, String suffix) {
        int n = value.length();
        for (int i = 0; i < n; i++) {
            if (!isUrlSafe(value.charAt(i))) {
                var out = new StringBuilder(prefix.length() + (n << 1) + suffix.length() + 16).append(prefix);
                if (i > 0) out.append(value, 0, i);
                appendQueryFrom(out, value, i, prefix.length());
                return out.append(suffix).toString();
            }
        }
        return prefix + value + suffix;
    }

    private static void appendQueryValue(StringBuilder url, String value) {
        int n = value.length();
        for (int i = 0; i < n; i++) {
            if (!isUrlSafe(value.charAt(i))) {
                int valueStart = url.length();
                if (i > 0) url.append(value, 0, i);
                appendQueryFrom(url, value, i, valueStart);
                return;
            }
        }
        url.append(value);
    }

    private static void appendQueryFrom(StringBuilder url, String value, int startIndex, int valueStart) {
        int start = startIndex;
        int n = value.length();
        for (int i = startIndex; i < n; i++) {
            char c = value.charAt(i);
            if (isUrlSafe(c)) continue;
            if (i > start) url.append(value, start, i);
            if (c == ' ') {
                url.append("%20");
            } else {
                int cp = value.codePointAt(i);
                if (Character.isSupplementaryCodePoint(cp)) {
                    i++;
                    appendQueryByte(url, 0xf0 | cp >> 18);
                    appendQueryByte(url, 0x80 | (cp >> 12 & 63));
                    appendQueryByte(url, 0x80 | (cp >> 6 & 63));
                } else if (Character.isSurrogate(c)) {
                    url.setLength(valueStart);
                    url.append(encode(value).replace("+", "%20"));
                    return;
                } else if (cp >= 0x800) {
                    appendQueryByte(url, 0xe0 | cp >> 12);
                    appendQueryByte(url, 0x80 | (cp >> 6 & 63));
                } else if (cp >= 0x80) {
                    appendQueryByte(url, 0xc0 | cp >> 6);
                }
                appendQueryByte(url, cp < 128 ? cp : 0x80 | (cp & 63));
            }
            start = i + 1;
        }
        if (start < n) url.append(value, start, n);
    }

    private static void appendQueryByte(StringBuilder url, int b) {
        url.append('%').append(HEX_CHARS[(b >> 4) & 15]).append(HEX_CHARS[b & 15]);
    }

    private String variable(String name) {
        String value = variables.get(name);
        if (value == null) {
            throw new IllegalArgumentException("Missing HTTP variable: " + name);
        }
        return value;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
