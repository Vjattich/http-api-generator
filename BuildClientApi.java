import java.io.IOException;
import java.lang.invoke.MethodHandles;
import javax.lang.model.SourceVersion;

private static final Pattern REQUEST = Pattern.compile("([A-Z]+)\\s+(.+?)(?:\\s+HTTP/\\S+)?");
private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([\\w.-]+)\\s*}}");
private static final Pattern DECLARED_VARIABLE = Pattern.compile("@([\\w.-]+)\\s*=.*");
private static final Pattern INSTANCE_VARIABLE = Pattern.compile(
        "@([\\w.-]+)\\s*=.*;\\s*instance(?:\\s*(?:#|//).*)?");
private static final Pattern RESPONSE = Pattern.compile(
        "(?:#|//)?\\s*@response\\s*([A-Z][\\w]*)?\\(([^()]*)\\)");
private static final Set<String> OBJECT_ZERO_ARG_METHODS = Set.of(
        "clone", "finalize", "getClass", "hashCode", "notify", "notifyAll", "toString", "wait");
private static final Set<String> RESERVED_TYPE_NAMES = Set.of(
        "ResponseJson", "FormBuffer", "JsonBuffer", "FastRequest",
        "JsonBodySubscriber", "ParseFailure", "BodySub",
        "IOException", "URI", "URLEncoder", "HttpClient", "HttpHeaders", "HttpRequest", "HttpResponse",
        "ByteBuffer", "StandardCharsets", "Duration", "ArrayList", "Arrays", "Collections",
        "List", "Map", "Objects", "Optional", "TreeMap",
        "CompletableFuture", "CompletionException", "CompletionStage", "Flow",
        "Object", "String", "Long", "Boolean", "BigDecimal", "Byte", "Character", "Integer", "Number",
        "Math", "System", "Throwable", "Exception", "RuntimeException",
        "IllegalArgumentException", "ArithmeticException", "Override", "SuppressWarnings", "Deprecated");

private record ResponseRecord(String name, String components) {
}

private record Endpoint(String title, String method, String url,
                        List<String> headers, String body, List<ResponseRecord> responses,
                        Map<String, Object> jsonResponse) {
}

private record SharedShape(String name, String codecName, Map<String, Object> sample) {
}

private record EndpointFlags(boolean queryEncoder, boolean formBuffer, boolean jsonBuffer) {
}

void main(String[] args) throws Exception {
    if (args.length < 1 || args.length > 2) {
        throw new IllegalArgumentException("Usage: java BuildClientApi.java <file.http> [output-directory]");
    }
    String input = args[0].startsWith("--") ? args[0].substring(2) : args[0];
    Path source = Path.of(input);
    String filename = source.getFileName().toString();
    if (!filename.endsWith(".http") || filename.length() == 5) {
        throw new IllegalArgumentException("Input must be a named .http file: " + source);
    }
    String stem = filename.substring(0, filename.length() - 5);
    String className = capitalize(SourceVersion.isIdentifier(stem) ? stem : identifier(stem)) + "Api";
    Path output = Path.of(args.length == 2 ? args[1] : ".").resolve(className + ".java");
    if (Files.exists(output) && Files.isSameFile(source, output)) {
        throw new IllegalArgumentException("Input and output must be different files");
    }
    var declaredVariables = new HashSet<String>();
    var instanceVariables = new HashSet<String>();
    var endpoints = parse(Files.readString(source), declaredVariables, instanceVariables);
    Files.writeString(output, generate(className, endpoints, declaredVariables, instanceVariables));
    IO.println(output);
}

private static List<Endpoint> parse(String source, Set<String> declaredVariables,
                                    Set<String> instanceVariables) {
    var endpoints = new ArrayList<Endpoint>();
    String[] sections = source.replaceFirst("^\\uFEFF", "").split("(?m)^###", -1);
    for (int section = 0; section < sections.length; section++) {
        String[] lines = sections[section].split("\\R", -1);
        String title = section == 0 ? "" : lines[0].strip();
        int index = section == 0 ? 0 : 1;
        var responses = new ArrayList<ResponseRecord>();
        Map<String, Object> jsonResponse = null;
        while (index < lines.length) {
            String line = lines[index].strip();
            var instanceVariable = INSTANCE_VARIABLE.matcher(line);
            var declaredVariable = DECLARED_VARIABLE.matcher(line);
            if (instanceVariable.matches()) {
                instanceVariables.add(instanceVariable.group(1));
                declaredVariables.add(instanceVariable.group(1));
                index = skipScriptBlockIfOpened(lines, index);
            } else if (declaredVariable.matches()) {
                declaredVariables.add(declaredVariable.group(1));
                index = skipScriptBlockIfOpened(lines, index);
            } else if (line.startsWith("={%") || line.startsWith("< {%") || line.startsWith("<{%")) {
                while (!lines[index].contains("%}")) {
                    if (++index == lines.length) {
                        throw new IllegalArgumentException("Unclosed HTTP script block");
                    }
                }
            } else if (line.matches("(?:#|//)?\\s*@response\\s*\\{.*")) {
                if (jsonResponse != null) {
                    throw new IllegalArgumentException("Duplicate JSON @response in section " + (section + 1));
                }
                int[] cursor = {index};
                jsonResponse = parseJsonResponse(lines, cursor, section + 1);
                index = cursor[0];
            } else if (line.matches("(?:#|//)?\\s*@response\\b.*")) {
                var response = RESPONSE.matcher(line);
                if (!response.matches()) {
                    throw new IllegalArgumentException("Invalid @response in section " + (section + 1));
                }
                String components = response.group(2).strip();
                if (!components.isEmpty()) {
                    for (String component : splitTopLevelComponents(components)) {
                        if (!isValidResponseComponent(component.strip())) {
                            throw new IllegalArgumentException("Invalid @response component: " + component);
                        }
                    }
                }
                responses.add(new ResponseRecord(response.group(1), components));
            } else if (!isPreamble(line)) {
                break;
            }
            index++;
        }
        if (index == lines.length) {
            continue;
        }
        var request = REQUEST.matcher(lines[index++].strip());
        if (!request.matches()) {
            throw new IllegalArgumentException("Expected an HTTP request in section " + (endpoints.size() + 1));
        }
        var headers = new ArrayList<String>();
        while (index < lines.length && !lines[index].isBlank()) {
            if (isResponseHandler(lines[index])) {
                break;
            }
            String header = lines[index++].strip();
            if (header.startsWith("#") || header.startsWith("//")) {
                continue;
            }
            if (header.indexOf(':') < 1) {
                throw new IllegalArgumentException("Invalid header in request " + (endpoints.size() + 1));
            }
            headers.add(header);
        }
        var body = new StringBuilder();
        if (index < lines.length && lines[index].isBlank()) {
            index++;
        }
        for (; index < lines.length && !isResponseHandler(lines[index]); index++) {
            body.append(lines[index]).append('\n');
        }
        if (jsonResponse != null && !responses.isEmpty()) {
            throw new IllegalArgumentException("Use a single @response format in section " + (section + 1));
        }
        endpoints.add(new Endpoint(title, request.group(1), request.group(2), headers,
                body.toString().strip(), responses, jsonResponse));
    }
    if (endpoints.isEmpty()) {
        throw new IllegalArgumentException("No HTTP requests found");
    }
    return endpoints;
}

private static int skipScriptBlockIfOpened(String[] lines, int index) {
    int open = lines[index].indexOf("{%");
    if (open >= 0 && lines[index].indexOf("%}", open + 2) < 0) {
        while (!lines[index].contains("%}")) {
            if (++index == lines.length) {
                throw new IllegalArgumentException("Unclosed HTTP script block");
            }
        }
    }
    return index;
}

private static Map<String, Object> parseJsonResponse(String[] lines, int[] cursor, int sectionNumber) {
    String firstLine = lines[cursor[0]].strip();
    String chunk = firstLine.substring(firstLine.indexOf('{'));
    var sb = new StringBuilder(chunk);
    int depth = 0;
    boolean inString = false;
    boolean escaped = false;
    for (int i = 0; i < chunk.length(); i++) {
        char c = chunk.charAt(i);
        if (inString) {
            if (escaped) escaped = false;
            else if (c == '\\') escaped = true;
            else if (c == '"') inString = false;
        } else if (c == '"') {
            inString = true;
        } else if (c == '{') {
            depth++;
        } else if (c == '}') {
            depth--;
        }
    }
    while (depth > 0) {
        if (++cursor[0] == lines.length) {
            throw new IllegalArgumentException("Unclosed JSON @response in section " + sectionNumber);
        }
        String next = lines[cursor[0]].strip();
        if (next.startsWith("#")) next = next.substring(1).strip();
        else if (next.startsWith("//")) next = next.substring(2).strip();
        sb.append('\n').append(next);
        for (int i = 0; i < next.length(); i++) {
            char c = next.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
            }
        }
    }
    return new ResponseExample(sb.toString()).object();
}

private static List<String> splitTopLevelComponents(String components) {
    var result = new ArrayList<String>();
    int depth = 0;
    int start = 0;
    for (int i = 0; i < components.length(); i++) {
        char c = components.charAt(i);
        if (c == '<') depth++;
        else if (c == '>' && depth > 0) depth--;
        else if (c == ',' && depth == 0) {
            result.add(components.substring(start, i));
            start = i + 1;
        }
    }
    result.add(components.substring(start));
    return result;
}

private static boolean isValidResponseComponent(String component) {
    int split = -1;
    for (int i = component.length() - 1; i >= 0; i--) {
        if (Character.isWhitespace(component.charAt(i))) {
            split = i;
            break;
        }
    }
    if (split <= 0) return false;
    String type = component.substring(0, split).strip();
    String name = component.substring(split + 1).strip();
    if (!SourceVersion.isIdentifier(name) || SourceVersion.isKeyword(name)
        || OBJECT_ZERO_ARG_METHODS.contains(name)) {
        return false;
    }
    return isValidJavaType(type);
}

private static boolean isValidJavaType(String type) {
    while (type.endsWith("[]")) {
        type = type.substring(0, type.length() - 2).strip();
    }
    int lt = type.indexOf('<');
    if (lt < 0) {
        return type.indexOf('>') < 0 && type.matches("[A-Za-z_][\\w.]*");
    }
    if (!type.endsWith(">")) return false;
    String raw = type.substring(0, lt).strip();
    if (!raw.matches("[A-Za-z_][\\w.]*")) return false;
    String args = type.substring(lt + 1, type.length() - 1).strip();
    if (args.isEmpty()) return false;
    for (String arg : splitTopLevelComponents(args)) {
        String a = arg.strip();
        if (a.equals("?")) continue;
        if (a.startsWith("? extends ")) a = a.substring(10).strip();
        else if (a.startsWith("? super ")) a = a.substring(8).strip();
        if (!isValidJavaType(a)) return false;
    }
    return true;
}

private static boolean isPreamble(String line) {
    return line.isEmpty() || line.startsWith("@") || line.startsWith("#") || line.startsWith("//");
}

private static boolean isResponseHandler(String line) {
    String s = line.stripLeading();
    return s.startsWith("> ") || s.startsWith(">{%") || s.startsWith(">>");
}

private static String generate(String className, List<Endpoint> endpoints,
                               Set<String> declaredVariables,
                               Set<String> instanceVariables) throws IOException {
    var publicApi = new StringBuilder();
    var privateFields = new StringBuilder();
    var privateMethods = new StringBuilder();
    var privateCodecs = new StringBuilder();
    var instanceUris = new LinkedHashMap<String, String>();
    var instanceVarFields = new LinkedHashMap<String, String>();
    var staticHeaderFields = new LinkedHashMap<String, String>();
    var instanceHeaderFields = new LinkedHashMap<String, String>();
    var ctorInits = new StringBuilder();
    var names = new HashSet<>(Set.of("variable", "encode", "headersOf", "isUrlSafe",
            "buildQueryUrl", "appendQueryValue", "appendQueryFrom", "appendQueryByte",
            "hashCode", "toString", "clone", "finalize", "getClass", "notify", "notifyAll", "wait"));
    var fieldNames = new HashSet<>(Set.of(
            "client", "variables", "EMPTY_HEADERS", "SAFE_LO", "SAFE_HI", "HEX_CHARS"));
    var typeNames = new HashSet<>(RESERVED_TYPE_NAMES);
    typeNames.add(className);

    var sharedShapes = collectSharedShapes(endpoints, typeNames);

    boolean needsQueryEncoder = false;
    boolean needsFormBuffer = false;
    boolean needsJsonBuffer = false;
    for (Endpoint endpoint : endpoints) {
        var flags = appendEndpoint(className, publicApi, privateFields, privateMethods, privateCodecs,
                endpoint, names, fieldNames, typeNames, declaredVariables,
                instanceVariables, instanceUris, instanceVarFields,
                staticHeaderFields, instanceHeaderFields, ctorInits, sharedShapes);
        needsQueryEncoder |= flags.queryEncoder();
        needsFormBuffer |= flags.formBuffer();
        needsJsonBuffer |= flags.jsonBuffer();
    }
    for (SharedShape shape : sharedShapes.values()) {
        appendJsonResponse(className, publicApi, privateCodecs, typeNames,
                shape.name(), shape.codecName(), shape.sample(), sharedShapes, false);
    }

    boolean typedResponses = endpoints.stream().anyMatch(endpoint -> endpoint.jsonResponse() != null);
    var body = new StringBuilder();
    instanceVarFields.forEach((varName, field) -> body.append("        this.").append(field)
            .append(" = variable(").append(literal(varName)).append(");\n"));
    instanceUris.forEach((url, field) -> body.append("        this.").append(field)
            .append(" = URI.create(").append(template(url, true)).append(");\n"));
    body.append(ctorInits);
    String ctorBody = body.toString();

    var rest = new StringBuilder();
    rest.append(privateFields);
    rest.append(privateMethods);
    rest.append(privateCodecs);
    String restCode = rest.toString();

    boolean needsEmptyHeaders = restCode.contains("EMPTY_HEADERS") || ctorBody.contains("EMPTY_HEADERS");
    boolean needsHeadersOf = restCode.contains("headersOf(") || ctorBody.contains("headersOf(");
    boolean needsVariable = restCode.contains("variable(") || ctorBody.contains("variable(");
    boolean needsEncode = needsQueryEncoder || restCode.contains("encode(") || ctorBody.contains("encode(");

    var impl = new StringBuilder("\n    // Internal implementation\n\n");
    if (needsEmptyHeaders) {
        impl.append("    private static final HttpHeaders EMPTY_HEADERS = HttpHeaders.of(Map.of(), (k, v) -> true);\n");
    }
    impl.append("    private final HttpClient client;\n");
    if (needsVariable) {
        impl.append("    private final Map<String, String> variables;\n");
    }
    impl.append(restCode);
    impl.append("""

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
            """);
    if (needsHeadersOf) {
        impl.append("""

                private static HttpHeaders headersOf(String... pairs) {
                    var map = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
                    for (int i = 0; i < pairs.length; i += 2) {
                        map.computeIfAbsent(pairs[i], ignored -> new ArrayList<>(1)).add(pairs[i + 1]);
                    }
                    return HttpHeaders.of(map, (k, v) -> true);
                }
            """);
    }
    if (typedResponses) {
        impl.append("""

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
            """);
        impl.append(responseParser());
    }
    if (needsQueryEncoder || needsFormBuffer) {
        impl.append("""

                private static final long SAFE_LO = (0x3FFL << '0') | (1L << '-') | (1L << '.') | (1L << '*');
                private static final long SAFE_HI = (0x3FFFFFFL << ('A' - 64))
                        | (0x3FFFFFFL << ('a' - 64)) | (1L << ('_' - 64));

                private static boolean isUrlSafe(char c) {
                    return c < 64 ? ((SAFE_LO >>> c) & 1L) != 0
                            : c < 128 && ((SAFE_HI >>> (c - 64)) & 1L) != 0;
                }
            """);
    }
    if (needsFormBuffer) {
        impl.append("""

                private static final class FormBuffer {
                    private static final byte[] HEX = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);
                    private byte[] buf;
                    private int len;

                    FormBuffer(int capacity) {
                        this.buf = new byte[Math.max(16, capacity)];
                    }

                    int length() {
                        return len;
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

                    void appendValue(String value) {
                        int n = value.length();
                        ensure(n);
                        byte[] b = buf;
                        int p = len;
                        int cap = b.length;
                        for (int i = 0; i < n; i++) {
                            char c = value.charAt(i);
                            if (isUrlSafe(c)) {
                                if (p == cap) { len = p; ensure(n - i); b = buf; cap = b.length; }
                                b[p++] = (byte) c;
                            } else if (c == ' ') {
                                if (p == cap) { len = p; ensure(n - i); b = buf; cap = b.length; }
                                b[p++] = '+';
                            } else if (c < 0x80) {
                                if (p + 3 > cap) { len = p; ensure((n - i) + 3); b = buf; cap = b.length; }
                                b[p++] = '%';
                                b[p++] = HEX[c >> 4];
                                b[p++] = HEX[c & 15];
                            } else {
                                len = p;
                                i = appendUtf8Percent(value, i, c);
                                p = len;
                                b = buf;
                                cap = b.length;
                            }
                        }
                        len = p;
                    }

                    private int appendUtf8Percent(String value, int i, char c) {
                        int cp = value.codePointAt(i);
                        if (Character.isSupplementaryCodePoint(cp)) {
                            appendPercent(0xf0 | (cp >> 18));
                            appendPercent(0x80 | ((cp >> 12) & 63));
                            appendPercent(0x80 | ((cp >> 6) & 63));
                            appendPercent(0x80 | (cp & 63));
                            return i + 1;
                        } else if (Character.isSurrogate(c)) {
                            appendPercent('?');
                        } else if (cp >= 0x800) {
                            appendPercent(0xe0 | (cp >> 12));
                            appendPercent(0x80 | ((cp >> 6) & 63));
                            appendPercent(0x80 | (cp & 63));
                        } else {
                            appendPercent(0xc0 | (cp >> 6));
                            appendPercent(0x80 | (cp & 63));
                        }
                        return i;
                    }

                    private void appendPercent(int b) {
                        ensure(3);
                        buf[len++] = '%';
                        buf[len++] = HEX[(b >> 4) & 15];
                        buf[len++] = HEX[b & 15];
                    }

                    private void ensure(int extra) {
                        int required = len + extra;
                        if (Integer.compareUnsigned(required, buf.length) > 0) {
                            if (required < 0) throw new IllegalArgumentException("Form payload too large");
                            int doubled = buf.length >= (Integer.MAX_VALUE >> 1) ? Integer.MAX_VALUE : buf.length << 1;
                            buf = Arrays.copyOf(buf, Math.max(doubled, required));
                        }
                    }

                    Optional<HttpRequest.BodyPublisher> toPublisher() {
                        return len == 0
                                ? FastRequest.NO_BODY
                                : Optional.of(HttpRequest.BodyPublishers.ofByteArray(buf, 0, len));
                    }
                }
            """);
    }
    if (needsJsonBuffer) {
        impl.append("""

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
                            if (c >= 0x20 && c < 0x7F && c != '"' && c != '\\\\') {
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
                        if (c == '"' || c == '\\\\') {
                            ensure(rem + 1);
                            buf[len++] = '\\\\';
                            buf[len++] = (byte) c;
                        } else if (c == '\\n') {
                            ensure(rem + 1);
                            buf[len++] = '\\\\';
                            buf[len++] = 'n';
                        } else if (c == '\\r') {
                            ensure(rem + 1);
                            buf[len++] = '\\\\';
                            buf[len++] = 'r';
                        } else if (c == '\\t') {
                            ensure(rem + 1);
                            buf[len++] = '\\\\';
                            buf[len++] = 't';
                        } else if (c == '\\b') {
                            ensure(rem + 1);
                            buf[len++] = '\\\\';
                            buf[len++] = 'b';
                        } else if (c == '\\f') {
                            ensure(rem + 1);
                            buf[len++] = '\\\\';
                            buf[len++] = 'f';
                        } else if (c < 0x20) {
                            ensure(rem + 5);
                            buf[len++] = '\\\\';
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
            """);
    }
    if (needsQueryEncoder) {
        impl.append("""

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
            """);
    }
    if (needsVariable) {
        impl.append("""

                private String variable(String name) {
                    String value = variables.get(name);
                    if (value == null) {
                        throw new IllegalArgumentException("Missing HTTP variable: " + name);
                    }
                    return value;
                }
            """);
    }
    if (needsEncode) {
        impl.append("""

                private static String encode(String value) {
                    return URLEncoder.encode(value, StandardCharsets.UTF_8);
                }
            """);
    }
    impl.append("}\n");

    String publicCode = publicApi.toString();
    String implCode = impl.toString();
    boolean usesStandardCharsets = implCode.contains("StandardCharsets.") || ctorBody.contains("StandardCharsets.");
    boolean usesArrayList = implCode.contains("ArrayList<") || implCode.contains("ArrayList<>(");
    boolean usesArrays = implCode.contains("Arrays.");
    boolean usesCollections = implCode.contains("Collections.");
    boolean usesList = implCode.contains("List<") || implCode.contains("List.") || publicCode.contains("List<");

    var java = new StringBuilder();
    java.append("import java.io.IOException;\n");
    java.append("import java.net.URI;\n");
    if (needsEncode) java.append("import java.net.URLEncoder;\n");
    java.append("import java.net.http.HttpClient;\n");
    java.append("import java.net.http.HttpHeaders;\n");
    java.append("import java.net.http.HttpRequest;\n");
    java.append("import java.net.http.HttpResponse;\n");
    if (typedResponses) java.append("import java.nio.ByteBuffer;\n");
    if (usesStandardCharsets) java.append("import java.nio.charset.StandardCharsets;\n");
    java.append("import java.time.Duration;\n");
    if (usesArrayList) java.append("import java.util.ArrayList;\n");
    if (usesArrays) java.append("import java.util.Arrays;\n");
    if (usesCollections) java.append("import java.util.Collections;\n");
    if (usesList) java.append("import java.util.List;\n");
    java.append("import java.util.Map;\n");
    java.append("import java.util.Objects;\n");
    java.append("import java.util.Optional;\n");
    if (needsHeadersOf) java.append("import java.util.TreeMap;\n");
    java.append("import java.util.concurrent.CompletableFuture;\n");
    if (typedResponses) {
        java.append("import java.util.concurrent.CompletionException;\n");
        java.append("import java.util.concurrent.CompletionStage;\n");
        java.append("import java.util.concurrent.Flow;\n");
    }

    java.append("\npublic final class ").append(className).append(" {\n");
    java.append("    public ").append(className).append("(Map<String, String> variables) {\n");
    java.append("        this(HttpClient.newHttpClient(), Map.copyOf(variables));\n    }\n\n");
    java.append("    public ").append(className).append("(HttpClient client, Map<String, String> variables) {\n");
    java.append("        this.client = Objects.requireNonNull(client);\n");
    if (needsVariable) {
        java.append("        this.variables = Map.copyOf(variables);\n");
    } else {
        java.append("        Map.copyOf(variables);\n");
    }
    java.append(ctorBody);
    java.append("    }\n");
    java.append(publicCode);
    java.append(implCode);
    return java.toString();
}

private static Map<String, SharedShape> collectSharedShapes(List<Endpoint> endpoints, Set<String> typeNames) {
    var counts = new LinkedHashMap<String, Integer>();
    var labels = new LinkedHashMap<String, String>();
    var samples = new LinkedHashMap<String, Map<String, Object>>();
    for (Endpoint endpoint : endpoints) {
        if (endpoint.jsonResponse() == null) continue;
        endpoint.jsonResponse().forEach((key, value) ->
                scanNestedShapes(fieldLabel(key), value, counts, labels, samples));
    }
    var shared = new LinkedHashMap<String, SharedShape>();
    counts.forEach((sig, count) -> {
        if (count > 1) {
            String name = unique(labels.get(sig), typeNames);
            String codecName = unique(name + "Codec", typeNames);
            shared.put(sig, new SharedShape(name, codecName, samples.get(sig)));
        }
    });
    return shared;
}

private static void scanNestedShapes(String label, Object sample,
                                     Map<String, Integer> counts,
                                     Map<String, String> labels,
                                     Map<String, Map<String, Object>> samples) {
    switch (sample) {
        case Map<?, ?> raw -> {
            Map<String, Object> object = ResponseExample.fields(raw);
            String sig = shapeSignature(object);
            counts.merge(sig, 1, Integer::sum);
            labels.putIfAbsent(sig, label);
            samples.putIfAbsent(sig, object);
            object.forEach((key, value) -> scanNestedShapes(fieldLabel(key), value, counts, labels, samples));
        }
        case List<?> list -> {
            if (list.size() == 1 && list.getFirst() != null) {
                scanNestedShapes(label, list.getFirst(), counts, labels, samples);
            }
        }
        case null, default -> {
        }
    }
}

private static String shapeSignature(Object sample) {
    return switch (sample) {
        case Map<?, ?> raw -> {
            Map<String, Object> object = ResponseExample.fields(raw);
            var sb = new StringBuilder("{");
            object.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(e -> sb.append(e.getKey().length()).append(':').append(e.getKey())
                            .append('=').append(shapeSignature(e.getValue())).append(','));
            yield sb.append('}').toString();
        }
        case List<?> list -> list.size() == 1 && list.getFirst() != null
                ? "[" + shapeSignature(list.getFirst()) + "]" : "[]";
        case String ignored -> "S";
        case Boolean ignored -> "B";
        case java.math.BigDecimal n -> n.scale() <= 0 && n.precision() - n.scale() < 19 ? "L" : "D";
        case null -> "O";
        default -> "?";
    };
}

private static String fieldLabel(String key) {
    return capitalize(identifier(key.replaceAll("([a-z0-9])([A-Z])", "$1 $2")));
}

private static int authorityEnd(String value) {
    int schemeSep = value.indexOf("://");
    if (schemeSep <= 0) return 0;
    for (int i = 0; i < schemeSep; i++) {
        if ("/?#".indexOf(value.charAt(i)) >= 0) return 0;
    }
    int end = schemeSep + 3;
    while (end < value.length() && "/?#".indexOf(value.charAt(end)) < 0) {
        end++;
    }
    return end;
}

private static EndpointFlags appendEndpoint(String className, StringBuilder publicApi,
                                            StringBuilder privateFields,
                                            StringBuilder privateMethods, StringBuilder privateCodecs,
                                            Endpoint endpoint, Set<String> names,
                                            Set<String> fieldNames,
                                            Set<String> typeNames, Set<String> declaredVariables,
                                            Set<String> instanceVariables,
                                            Map<String, String> instanceUris,
                                            Map<String, String> instanceVarFields,
                                            Map<String, String> staticHeaderFields,
                                            Map<String, String> instanceHeaderFields,
                                            StringBuilder ctorInits,
                                            Map<String, SharedShape> sharedShapes) {
    String label = endpoint.title().isBlank() ? endpoint.method() + " " + endpoint.url() : endpoint.title();
    String methodName = unique(identifier(label), names);
    String asyncMethodName = unique(methodName + "Async", names);
    String buildHelperName = unique("_build" + capitalize(methodName), names);
    String parseHelperName = unique("_parse" + capitalize(methodName), names);
    String constPrefix = methodName.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
    String recordName = unique(capitalize(methodName) + "Request", typeNames);
    boolean form = false;
    boolean jsonBody = false;
    boolean anyHeaderVariable = false;
    boolean allHeaderVarsInstance = true;
    var headerPairs = new ArrayList<String>();
    for (String header : endpoint.headers()) {
        int colon = header.indexOf(':');
        String name = header.substring(0, colon).strip();
        String value = header.substring(colon + 1).strip();
        if (name.equalsIgnoreCase("Content-Type")) {
            String mediaType = value.split(";", 2)[0].strip();
            form = mediaType.equalsIgnoreCase("application/x-www-form-urlencoded");
            jsonBody = mediaType.equalsIgnoreCase("application/json");
        }
        if (VARIABLE.matcher(value).find()) {
            anyHeaderVariable = true;
            allHeaderVarsInstance &= VARIABLE.matcher(value).results()
                    .allMatch(m -> instanceVariables.contains(m.group(1)));
        }
        headerPairs.add(literal(name));
        headerPairs.add(template(value, false));
    }

    String headersExpr;
    String lazyHeadersField = null;
    String headersInitExpr = headerPairs.isEmpty() ? "EMPTY_HEADERS"
            : "headersOf(" + String.join(", ", headerPairs) + ")";
    if (headerPairs.isEmpty()) {
        headersExpr = "EMPTY_HEADERS";
    } else if (!anyHeaderVariable) {
        String field = staticHeaderFields.get(headersInitExpr);
        if (field == null) {
            field = unique(constPrefix + "_HEADERS", fieldNames);
            staticHeaderFields.put(headersInitExpr, field);
            privateFields.append("\n    private static final HttpHeaders ").append(field)
                    .append(" = ").append(headersInitExpr).append(";\n");
        }
        headersExpr = field;
    } else if (allHeaderVarsInstance) {
        String field = instanceHeaderFields.get(headersInitExpr);
        if (field == null) {
            field = unique(methodName + "Headers", fieldNames);
            instanceHeaderFields.put(headersInitExpr, field);
            privateFields.append("\n    private final HttpHeaders ").append(field).append(";\n");
            ctorInits.append("        this.").append(field).append(" = ").append(headersInitExpr).append(";\n");
        }
        headersExpr = field;
    } else {
        lazyHeadersField = unique(methodName + "Headers", fieldNames);
        privateFields.append("\n    private volatile HttpHeaders ").append(lazyHeadersField).append(";\n");
        headersExpr = "_hdrs";
    }

    var params = new ArrayList<String>();
    var paramList = new ArrayList<String>();
    var fieldParameters = new LinkedHashMap<String, String>();
    var pathParamSet = new LinkedHashSet<String>();
    var queryParamSet = new LinkedHashSet<String>();
    var fragmentParamSet = new LinkedHashSet<String>();
    var formParamSet = new LinkedHashSet<String>();
    var rawQueryFields = new ArrayList<String>();
    var queryFields = new ArrayList<String>();
    var fixedQueryFields = new ArrayList<String>();
    var formFields = new ArrayList<String>();
    var jsonBodyWrites = new ArrayList<String>();
    var paramNames = new HashSet<>(Set.of("clone", "finalize", "getClass", "hashCode",
            "notify", "notifyAll", "toString", "wait",
            "_req", "_res", "_body", "_bytes", "_uri", "_reqUri", "_base", "_baseLen", "_url",
            "_form", "_jbuf", "_json", "_result", "_hdrs"));
    String url = endpoint.url();
    int fragmentIndex = url.indexOf('#');
    String fragment = fragmentIndex < 0 ? "" : url.substring(fragmentIndex);
    String urlWithoutFragment = fragmentIndex < 0 ? url : url.substring(0, fragmentIndex);
    int queryIndex = urlWithoutFragment.indexOf('?');
    String baseUrl = queryIndex >= 0 ? urlWithoutFragment.substring(0, queryIndex) : urlWithoutFragment;
    if (queryIndex < 0 && fragmentIndex >= 0) {
        baseUrl = url;
        fragment = "";
    }

    int authEnd = authorityEnd(baseUrl);
    int pathParamOccurrences = 0;
    int singlePathStart = -1;
    int singlePathEnd = -1;
    String singlePathParam = null;
    boolean baseHasConfigVar = false;
    boolean allBaseConfigVarsInstance = true;
    var pathMatcher = VARIABLE.matcher(baseUrl);
    while (pathMatcher.find()) {
        String varName = pathMatcher.group(1);
        boolean inPath = pathMatcher.start() >= authEnd && (authEnd > 0 || pathMatcher.start() > 0);
        if (inPath && !declaredVariables.contains(varName)) {
            String param = registerParam(varName, params, paramList, paramNames, fieldParameters);
            pathParamSet.add(param);
            pathParamOccurrences++;
            singlePathStart = pathMatcher.start();
            singlePathEnd = pathMatcher.end();
            singlePathParam = param;
        } else {
            baseHasConfigVar = true;
            allBaseConfigVarsInstance &= instanceVariables.contains(varName);
        }
    }
    boolean hasPathParams = !pathParamSet.isEmpty();

    boolean hasDynamicQueryOrFragment = false;
    if (queryIndex >= 0) {
        for (String field : urlWithoutFragment.substring(queryIndex + 1).split("&")) {
            if (field.isEmpty()) continue;
            var qm = VARIABLE.matcher(field);
            while (qm.find()) {
                if (!instanceVariables.contains(qm.group(1))) {
                    hasDynamicQueryOrFragment = true;
                    break;
                }
            }
            if (hasDynamicQueryOrFragment) break;
        }
        if (!hasDynamicQueryOrFragment && !fragment.isEmpty()) {
            var fm = VARIABLE.matcher(fragment);
            while (fm.find()) {
                if (!declaredVariables.contains(fm.group(1))) {
                    hasDynamicQueryOrFragment = true;
                    break;
                }
            }
        }
    }

    int staticQueryChars = 0;
    int leadingFixedQueryCount = 0;
    boolean hasInstanceQueryVar = false;
    boolean usesQueryEncoderInUrl = hasPathParams;
    boolean[] queryAfterUnconditional = {false};
    boolean[] queryUsesBaseLen = {false};
    if (queryIndex >= 0 && !hasPathParams && !hasDynamicQueryOrFragment) {
        baseUrl = url;
        fragment = "";
        baseHasConfigVar = false;
        allBaseConfigVarsInstance = true;
        var fullMatcher = VARIABLE.matcher(baseUrl);
        while (fullMatcher.find()) {
            baseHasConfigVar = true;
            allBaseConfigVarsInstance &= instanceVariables.contains(fullMatcher.group(1));
        }
    } else if (queryIndex >= 0) {
        for (String field : urlWithoutFragment.substring(queryIndex + 1).split("&")) {
            if (field.isEmpty()) continue;
            rawQueryFields.add(field);
            if (!VARIABLE.matcher(field).find()) {
                fixedQueryFields.add(field);
            } else {
                var qm = VARIABLE.matcher(field);
                while (qm.find()) {
                    if (instanceVariables.contains(qm.group(1))) hasInstanceQueryVar = true;
                }
            }
            String stripped = VARIABLE.matcher(field).replaceAll("");
            staticQueryChars += stripped.length() + 1;
        }
        if (!hasPathParams && !baseHasConfigVar) {
            while (leadingFixedQueryCount < rawQueryFields.size()
                   && !VARIABLE.matcher(rawQueryFields.get(leadingFixedQueryCount)).find()) {
                leadingFixedQueryCount++;
            }
        }
        if (leadingFixedQueryCount > 0) {
            queryAfterUnconditional[0] = true;
        }
        for (int i = 0; i < rawQueryFields.size(); i++) {
            String field = rawQueryFields.get(i);
            if (i < leadingFixedQueryCount) continue;
            if (VARIABLE.matcher(field).find()) usesQueryEncoderInUrl = true;
            queryFields.add(queryField(field, i == 0, queryAfterUnconditional, queryUsesBaseLen,
                    params, paramList, paramNames, fieldParameters, queryParamSet,
                    instanceVariables, instanceVarFields, fieldNames, privateFields));
        }
        if (!fragment.isEmpty()) {
            var fm = VARIABLE.matcher(fragment);
            while (fm.find()) {
                String varName = fm.group(1);
                if (!declaredVariables.contains(varName)) {
                    String param = registerParam(varName, params, paramList, paramNames, fieldParameters);
                    fragmentParamSet.add(param);
                    usesQueryEncoderInUrl = true;
                }
            }
        }
    }
    var queryParameters = List.copyOf(queryParamSet);
    boolean hasFragmentParams = !fragmentParamSet.isEmpty();

    String rawBody = endpoint.body();
    if (form && !rawBody.isEmpty()) {
        rawBody = rawBody.replaceAll("&\\s*\\R\\s*|\\s*\\R\\s*&", "&").replaceAll("\\R", "");
    }

    String bodyOptionalExpr = "FastRequest.NO_BODY";
    boolean usesFormBuffer = false;
    boolean usesJsonBuffer = false;
    int staticFormChars = 0;
    String staticBodyField = null;
    var formInstanceVarFields = new LinkedHashSet<String>();
    if (form && !rawBody.isEmpty()) {
        if (!VARIABLE.matcher(rawBody).find()) {
            staticBodyField = unique(constPrefix + "_BODY", fieldNames);
            bodyOptionalExpr = staticBodyField;
        } else {
            usesFormBuffer = true;
            String[] splitForm = rawBody.split("&", -1);
            boolean[] formAfterUnconditional = {false};
            for (int i = 0; i < splitForm.length; i++) {
                String field = splitForm[i];
                formFields.add(formField(field, i == 0, formAfterUnconditional,
                        params, paramList, paramNames, fieldParameters, formParamSet,
                        instanceVariables, instanceVarFields, formInstanceVarFields, fieldNames, privateFields));
                staticFormChars += VARIABLE.matcher(field).replaceAll("").length() + 1;
            }
            bodyOptionalExpr = "_form.toPublisher()";
        }
    } else if (jsonBody && !rawBody.isEmpty() && VARIABLE.matcher(rawBody).find()) {
        usesJsonBuffer = true;
        compileJsonBody(rawBody, jsonBodyWrites, params, paramList, paramNames, fieldParameters,
                instanceVariables, instanceVarFields, fieldNames, privateFields);
        bodyOptionalExpr = "_jbuf.toPublisher()";
    } else if (!rawBody.isEmpty()) {
        String parameter = unique("body", paramNames);
        params.add("String " + parameter);
        paramList.add(parameter);
        bodyOptionalExpr = "Optional.of(HttpRequest.BodyPublishers.ofString(" + parameter + "))";
    }

    boolean typedResponse = endpoint.jsonResponse() != null;
    boolean staticOrNoBody = rawBody.isEmpty() || staticBodyField != null;
    boolean reusableRequest = params.isEmpty() && staticOrNoBody && !usesFormBuffer && !usesJsonBuffer;
    String responseType = endpoint.responses().isEmpty() && !typedResponse ? null
            : unique(capitalize(methodName) + "Response", typeNames);
    String responseCodec = typedResponse ? unique(responseType + "Codec", typeNames) : null;
    boolean variableUrl = !hasPathParams && baseHasConfigVar;
    boolean instanceUrl = variableUrl && allBaseConfigVarsInstance;
    String uriField = constPrefix + "_URI";
    String uriExpression = "URI.create(" + template(baseUrl, true) + ")";
    boolean staticUriPending = false;
    if (!hasPathParams) {
        if (instanceUrl) {
            uriField = instanceUris.get(baseUrl);
            if (uriField == null) {
                uriField = unique(methodName + "Uri", fieldNames);
                instanceUris.put(baseUrl, uriField);
                privateFields.append("\n    private final URI ").append(uriField).append(";\n");
            }
        } else if (variableUrl) {
            if (reusableRequest) {
                uriField = uriExpression;
            } else {
                uriField = unique(methodName + "Uri", fieldNames);
                privateFields.append("\n    private volatile URI ").append(uriField).append(";\n");
            }
        } else {
            uriField = unique(constPrefix + "_URI", fieldNames);
            staticUriPending = true;
        }
    }
    if (staticBodyField != null) {
        privateFields.append("\n    private static final Optional<HttpRequest.BodyPublisher> ").append(staticBodyField)
                .append(" = Optional.of(HttpRequest.BodyPublishers.ofByteArray(")
                .append(literal(rawBody)).append(".getBytes(StandardCharsets.UTF_8)));\n");
    }

    publicApi.append("\n    public record ").append(recordName).append("(")
            .append(String.join(", ", params)).append(") {}\n");
    if (typedResponse) {
        appendJsonResponse(className, publicApi, privateCodecs, typeNames,
                responseType, responseCodec, endpoint.jsonResponse(), sharedShapes, true);
    } else if (responseType != null) {
        appendResponse(className, publicApi, endpoint.responses(), responseType, methodName);
    }

    String defaultRequestExpr = null;
    String fallback = !hasPathParams && !rawQueryFields.isEmpty() && !queryParameters.isEmpty()
                      && !hasInstanceQueryVar && (!variableUrl || instanceUrl)
                      && !VARIABLE.matcher(fragment).find()
            ? appendDefaultUri(privateFields, ctorInits, fieldNames, methodName, uriField,
                    baseUrl, instanceUrl, fixedQueryFields, fragment) : null;
    if (fallback != null && staticOrNoBody && !usesFormBuffer && !usesJsonBuffer) {
        if (!instanceUrl && !anyHeaderVariable) {
            String field = unique(constPrefix + "_DEFAULT_REQUEST", fieldNames);
            privateFields.append("\n    private static final HttpRequest ").append(field)
                    .append(" = new FastRequest(").append(fallback).append(", ")
                    .append(literal(endpoint.method())).append(", ").append(headersExpr)
                    .append(", ").append(bodyOptionalExpr).append(");\n");
            defaultRequestExpr = field;
        } else if (!anyHeaderVariable || allHeaderVarsInstance) {
            String field = unique(methodName + "DefaultRequest", fieldNames);
            privateFields.append("\n    private final HttpRequest ").append(field).append(";\n");
            ctorInits.append("        this.").append(field).append(" = new FastRequest(")
                    .append(fallback).append(", ").append(literal(endpoint.method())).append(", ")
                    .append(headersExpr).append(", ").append(bodyOptionalExpr).append(");\n");
            defaultRequestExpr = field;
        }
    }

    String singleQueryPrefixField = null;
    String singleQuerySuffix = "";
    String singleQueryParam = null;
    if (!hasPathParams && !rawQueryFields.isEmpty() && fallback != null && !hasInstanceQueryVar
        && (!variableUrl || instanceUrl) && !VARIABLE.matcher(fragment).find()
        && queryParameters.size() == 1
        && rawQueryFields.size() - fixedQueryFields.size() == 1) {
        int dynIdx = -1;
        for (int i = 0; i < rawQueryFields.size(); i++) {
            if (VARIABLE.matcher(rawQueryFields.get(i)).find()) {
                dynIdx = i;
                break;
            }
        }
        String dynField = rawQueryFields.get(dynIdx);
        String dynStripped = VARIABLE.matcher(dynField).replaceAll("");
        var m = VARIABLE.matcher(dynField);
        if (!dynStripped.isEmpty() && m.find() && !m.find(m.end())) {
            m.reset();
            m.find();
            var queryHead = new StringBuilder("?");
            for (int i = 0; i < dynIdx; i++) {
                queryHead.append(rawQueryFields.get(i)).append('&');
            }
            queryHead.append(dynField, 0, m.start());
            var after = new StringBuilder(dynField.substring(m.end()));
            for (int i = dynIdx + 1; i < rawQueryFields.size(); i++) {
                after.append('&').append(rawQueryFields.get(i));
            }
            after.append(fragment);
            singleQuerySuffix = after.toString();
            singleQueryParam = queryParameters.getFirst();
            if (!instanceUrl) {
                singleQueryPrefixField = unique(constPrefix + "_QUERY_PREFIX", fieldNames);
                privateFields.append("\n    private static final String ").append(singleQueryPrefixField)
                        .append(" = ").append(literal(baseUrl + queryHead)).append(";\n");
            } else {
                singleQueryPrefixField = unique(methodName + "QueryPrefix", fieldNames);
                privateFields.append("\n    private final String ").append(singleQueryPrefixField).append(";\n");
                ctorInits.append("        this.").append(singleQueryPrefixField).append(" = ")
                        .append(template(baseUrl, true)).append(" + ").append(literal(queryHead.toString())).append(";\n");
            }
        }
    }

    String singlePathPrefixField = null;
    String singlePathSuffix = "";
    if (hasPathParams && rawQueryFields.isEmpty() && fragment.isEmpty()
        && pathParamOccurrences == 1 && allBaseConfigVarsInstance) {
        String prefixRaw = baseUrl.substring(0, singlePathStart);
        String suffixRaw = baseUrl.substring(singlePathEnd);
        if (!VARIABLE.matcher(suffixRaw).find()) {
            singlePathSuffix = suffixRaw;
            if (!VARIABLE.matcher(prefixRaw).find()) {
                singlePathPrefixField = unique(constPrefix + "_PATH_PREFIX", fieldNames);
                privateFields.append("\n    private static final String ").append(singlePathPrefixField)
                        .append(" = ").append(literal(prefixRaw)).append(";\n");
            } else {
                singlePathPrefixField = unique(methodName + "PathPrefix", fieldNames);
                privateFields.append("\n    private final String ").append(singlePathPrefixField).append(";\n");
                ctorInits.append("        this.").append(singlePathPrefixField).append(" = ")
                        .append(template(prefixRaw, true)).append(";\n");
            }
        }
    }

    StringBuilder requestCode = new StringBuilder();
    if (lazyHeadersField != null) {
        requestCode.append("        HttpHeaders _hdrs = ").append(lazyHeadersField).append(";\n")
                .append("        if (_hdrs == null) {\n")
                .append("            _hdrs = ").append(headersInitExpr).append(";\n")
                .append("            ").append(lazyHeadersField).append(" = _hdrs;\n")
                .append("        }\n");
    }
    String requestUri = uriField;
    if (hasPathParams) {
        if (singlePathPrefixField != null) {
            String urlExpr = singlePathSuffix.isEmpty()
                    ? "buildQueryUrl(" + singlePathPrefixField + ", Objects.requireNonNull(" + singlePathParam + "))"
                    : "buildQueryUrl(" + singlePathPrefixField + ", Objects.requireNonNull(" + singlePathParam + "), "
                      + literal(singlePathSuffix) + ")";
            requestCode.append("        URI _reqUri = URI.create(").append(urlExpr).append(");\n");
        } else {
            for (String p : pathParamSet) {
                requestCode.append("        Objects.requireNonNull(").append(p).append(");\n");
            }
            var capExpr = new StringBuilder().append(baseUrl.length() + staticQueryChars + fragment.length() + 16);
            for (String p : pathParamSet) {
                capExpr.append(" + (").append(p).append(".length() << 1)");
            }
            for (String p : queryParameters) {
                if (pathParamSet.contains(p)) {
                    capExpr.append(" + (").append(p).append(".length() << 1)");
                } else {
                    capExpr.append(" + (").append(p).append(" != null ? ").append(p).append(".length() << 1 : 0)");
                }
            }
            for (String p : fragmentParamSet) {
                if (!pathParamSet.contains(p) && !queryParamSet.contains(p)) {
                    capExpr.append(" + (").append(p).append(" != null ? ").append(p).append(".length() << 1 : 0)");
                }
            }
            requestCode.append("        StringBuilder _url = new StringBuilder(").append(capExpr).append(");\n");
            var pm = VARIABLE.matcher(baseUrl);
            int pos = 0;
            while (pm.find()) {
                if (pm.start() > pos) {
                    requestCode.append("        _url.append(")
                            .append(literal(baseUrl.substring(pos, pm.start()))).append(");\n");
                }
                String varName = pm.group(1);
                boolean inPath = pm.start() >= authEnd && (authEnd > 0 || pm.start() > 0);
                if (inPath && !declaredVariables.contains(varName)) {
                    requestCode.append("        appendQueryValue(_url, ")
                            .append(fieldParameters.get(varName)).append(");\n");
                } else if (inPath) {
                    requestCode.append("        appendQueryValue(_url, variable(")
                            .append(literal(varName)).append("));\n");
                    usesQueryEncoderInUrl = true;
                } else {
                    requestCode.append("        _url.append(variable(")
                            .append(literal(varName)).append("));\n");
                }
                pos = pm.end();
            }
            if (pos < baseUrl.length()) {
                requestCode.append("        _url.append(")
                        .append(literal(baseUrl.substring(pos))).append(");\n");
            }
            if (!queryFields.isEmpty()) {
                if (queryUsesBaseLen[0]) {
                    requestCode.append("        int _baseLen = _url.length();\n");
                }
                queryFields.forEach(requestCode::append);
            }
            if (!fragment.isEmpty()) {
                appendFragmentCode(requestCode, fragment, declaredVariables, fieldParameters, fragmentParamSet);
            }
            requestCode.append("        URI _reqUri = URI.create(_url.toString());\n");
        }
        requestUri = "_reqUri";
    } else {
        if (variableUrl && !instanceUrl && !reusableRequest) {
            requestCode.append("        URI _uri = ").append(uriField).append(";\n")
                    .append("        if (_uri == null) {\n")
                    .append("            _uri = ").append(uriExpression).append(";\n")
                    .append("            ").append(uriField).append(" = _uri;\n")
                    .append("        }\n");
            requestUri = "_uri";
        }
        if (!rawQueryFields.isEmpty()) {
            var allUrlParams = new ArrayList<>(queryParameters);
            for (String fp : fragmentParamSet) {
                if (!queryParamSet.contains(fp)) allUrlParams.add(fp);
            }
            String absent = String.join(" && ", allUrlParams.stream()
                    .map(p -> p + " == null").toList());
            if (singleQueryPrefixField != null) {
                String urlExpr = singleQuerySuffix.isEmpty()
                        ? "buildQueryUrl(" + singleQueryPrefixField + ", " + singleQueryParam + ")"
                        : "buildQueryUrl(" + singleQueryPrefixField + ", " + singleQueryParam
                          + ", " + literal(singleQuerySuffix) + ")";
                if (defaultRequestExpr != null) {
                    requestCode.append("        if (").append(singleQueryParam).append(" == null) return ")
                            .append(defaultRequestExpr).append(";\n")
                            .append("        return new FastRequest(URI.create(").append(urlExpr).append("), ")
                            .append(literal(endpoint.method())).append(", ").append(headersExpr)
                            .append(", ").append(bodyOptionalExpr).append(");\n");
                    requestUri = null;
                } else {
                    requestCode.append("        URI _reqUri = ").append(singleQueryParam)
                            .append(" == null ? ").append(fallback)
                            .append(" : URI.create(").append(urlExpr).append(");\n");
                    requestUri = "_reqUri";
                }
            } else {
                boolean checkUnchanged = fragment.isEmpty() && !queryAfterUnconditional[0];
                boolean needBaseLen = queryUsesBaseLen[0] || checkUnchanged;
                var dynamic = new StringBuilder();
                if (!variableUrl) {
                    String initialUrl = leadingFixedQueryCount == 0
                            ? baseUrl
                            : baseUrl + "?" + String.join("&", rawQueryFields.subList(0, leadingFixedQueryCount));
                    var capExpr = new StringBuilder()
                            .append(baseUrl.length() + staticQueryChars + fragment.length() + 16);
                    for (String p : allUrlParams) {
                        capExpr.append(" + (").append(p).append(" != null ? ").append(p).append(".length() << 1 : 0)");
                    }
                    if (needBaseLen) {
                        dynamic.append("        int _baseLen = ").append(baseUrl.length()).append(";\n");
                    }
                    dynamic.append("        StringBuilder _url = new StringBuilder(").append(capExpr)
                            .append(").append(").append(literal(initialUrl)).append(");\n");
                } else {
                    var capExpr = new StringBuilder("_baseLen + ").append(staticQueryChars + fragment.length() + 16);
                    for (String p : allUrlParams) {
                        capExpr.append(" + (").append(p).append(" != null ? ").append(p).append(".length() << 1 : 0)");
                    }
                    dynamic.append("        String _base = ").append(requestUri).append(".toString();\n")
                            .append("        int _baseLen = _base.length();\n")
                            .append("        StringBuilder _url = new StringBuilder(").append(capExpr).append(").append(_base);\n");
                }
                queryFields.forEach(dynamic::append);
                if (!fragment.isEmpty()) {
                    appendFragmentCode(dynamic, fragment, declaredVariables, fieldParameters, fragmentParamSet);
                }
                if (defaultRequestExpr != null) {
                    requestCode.append("        if (").append(absent).append(") return ")
                            .append(defaultRequestExpr).append(";\n");
                    dynamic.append("        URI _reqUri = ");
                    if (checkUnchanged) dynamic.append("_url.length() == _baseLen ? ").append(requestUri).append(" : ");
                    dynamic.append("URI.create(_url.toString());\n");
                    dynamic.append("        return new FastRequest(_reqUri, ").append(literal(endpoint.method()))
                            .append(", ").append(headersExpr).append(", ").append(bodyOptionalExpr).append(");\n");
                    requestCode.append(dynamic);
                    requestUri = null;
                } else if (fallback != null) {
                    requestCode.append("        URI _reqUri;\n        if (").append(absent).append(") {\n")
                            .append("            _reqUri = ").append(fallback).append(";\n        } else {\n");
                    dynamic.append("        _reqUri = ");
                    if (checkUnchanged) dynamic.append("_url.length() == _baseLen ? ").append(requestUri).append(" : ");
                    dynamic.append("URI.create(_url.toString());\n");
                    requestCode.append(dynamic.toString().indent(4)).append("        }\n");
                    requestUri = "_reqUri";
                } else {
                    dynamic.append("        URI _reqUri = ");
                    if (checkUnchanged) dynamic.append("_url.length() == _baseLen ? ").append(requestUri).append(" : ");
                    dynamic.append("URI.create(_url.toString());\n");
                    requestCode.append(dynamic);
                    requestUri = "_reqUri";
                }
            }
        } else if (!fragment.isEmpty()) {
            var capExpr = new StringBuilder();
            var dynamic = new StringBuilder();
            if (!variableUrl) {
                capExpr.append(baseUrl.length() + fragment.length() + 16);
                for (String p : fragmentParamSet) {
                    capExpr.append(" + (").append(p).append(" != null ? ").append(p).append(".length() << 1 : 0)");
                }
                dynamic.append("        StringBuilder _url = new StringBuilder(").append(capExpr)
                        .append(").append(").append(literal(baseUrl)).append(");\n");
            } else {
                capExpr.append("_base.length() + ").append(fragment.length() + 16);
                for (String p : fragmentParamSet) {
                    capExpr.append(" + (").append(p).append(" != null ? ").append(p).append(".length() << 1 : 0)");
                }
                dynamic.append("        String _base = ").append(requestUri).append(".toString();\n")
                        .append("        StringBuilder _url = new StringBuilder(").append(capExpr).append(").append(_base);\n");
            }
            appendFragmentCode(dynamic, fragment, declaredVariables, fieldParameters, fragmentParamSet);
            dynamic.append("        URI _reqUri = URI.create(_url.toString());\n");
            requestCode.append(dynamic);
            requestUri = "_reqUri";
        }
    }
    if (requestUri != null) {
        if (usesFormBuffer) {
            var capExpr = new StringBuilder().append(Math.max(16, staticFormChars));
            for (String p : formParamSet) {
                capExpr.append(" + (").append(p).append(" != null ? ").append(p).append(".length() << 1 : 0)");
            }
            for (String vf : formInstanceVarFields) {
                capExpr.append(" + (").append(vf).append(".length() << 1)");
            }
            requestCode.append("        FormBuffer _form = new FormBuffer(").append(capExpr).append(");\n");
            formFields.forEach(requestCode::append);
        } else if (usesJsonBuffer) {
            requestCode.append("        JsonBuffer _jbuf = new JsonBuffer(")
                    .append(Math.max(64, rawBody.length() * 2)).append(");\n");
            jsonBodyWrites.forEach(requestCode::append);
        }
        requestCode.append("        return new FastRequest(")
                .append(requestUri).append(", ").append(literal(endpoint.method())).append(", ")
                .append(headersExpr).append(", ").append(bodyOptionalExpr).append(");\n");
    }

    String returnType = typedResponse ? responseType : "HttpResponse<String>";
    String cachedRequestExpr = null;
    String lazyRequestField = null;
    if (reusableRequest) {
        if (!variableUrl && !anyHeaderVariable) {
            cachedRequestExpr = unique(constPrefix + "_REQUEST", fieldNames);
            privateFields.append("\n    private static final HttpRequest ").append(cachedRequestExpr)
                    .append(" = new FastRequest(").append(uriField).append(", ")
                    .append(literal(endpoint.method())).append(", ").append(headersExpr)
                    .append(", ").append(bodyOptionalExpr).append(");\n");
        } else if ((!variableUrl || instanceUrl) && (!anyHeaderVariable || allHeaderVarsInstance)) {
            cachedRequestExpr = unique(methodName + "Request", fieldNames);
            privateFields.append("\n    private final HttpRequest ").append(cachedRequestExpr).append(";\n");
            ctorInits.append("        this.").append(cachedRequestExpr).append(" = new FastRequest(")
                    .append(uriField).append(", ").append(literal(endpoint.method())).append(", ")
                    .append(headersExpr).append(", ").append(bodyOptionalExpr).append(");\n");
        } else {
            lazyRequestField = unique(methodName + "Request", fieldNames);
            privateFields.append("\n    private volatile HttpRequest ").append(lazyRequestField).append(";\n");
        }
    }

    if (staticUriPending) {
        boolean uriReferenced = uriField.equals(fallback)
                || uriField.equals(requestUri)
                || (reusableRequest && !variableUrl && !anyHeaderVariable)
                || (reusableRequest && !variableUrl && allHeaderVarsInstance)
                || (lazyRequestField != null)
                || containsIdentifier(requestCode, uriField);
        if (uriReferenced) {
            privateFields.insert(0, "\n    private static final URI " + uriField + " = " + uriExpression + ";\n");
        }
    }

    String unpackArgs = String.join(", ", paramList.stream().map(p -> "arguments." + p + "()").toList());
    String forwardArgs = String.join(", ", paramList);

    if (!typedResponse && responseType != null) {
        publicApi.append("\n    /**\n")
                .append("     * @return the HTTP response. A successful JSON body has the shape of {@link ")
                .append(responseType).append("}.\n")
                .append("     */");
    }
    publicApi.append("\n    public ").append(returnType).append(" ").append(methodName).append("(")
            .append(recordName).append(" arguments) throws IOException, InterruptedException {\n")
            .append("        Objects.requireNonNull(arguments);\n")
            .append("        return ").append(methodName).append("(").append(unpackArgs).append(");\n    }\n");

    publicApi.append("\n    public CompletableFuture<").append(returnType).append("> ").append(asyncMethodName)
            .append("(").append(recordName).append(" arguments) {\n")
            .append("        Objects.requireNonNull(arguments);\n")
            .append("        return ").append(asyncMethodName).append("(").append(unpackArgs).append(");\n    }\n");

    privateMethods.append("\n    private ").append(returnType).append(" ").append(methodName).append("(")
            .append(String.join(", ", params)).append(") throws IOException, InterruptedException {\n");
    if (typedResponse) {
        privateMethods.append("        return ").append(parseHelperName).append("(client.send(")
                .append(buildHelperName).append("(").append(forwardArgs)
                .append("), ").append(responseCodec).append(".BODY_HANDLER));\n    }\n");
    } else {
        privateMethods.append("        return client.send(").append(buildHelperName).append("(").append(forwardArgs)
                .append("), HttpResponse.BodyHandlers.ofString());\n    }\n");
    }

    privateMethods.append("\n    private CompletableFuture<").append(returnType).append("> ").append(asyncMethodName)
            .append("(").append(String.join(", ", params)).append(") {\n");
    if (typedResponse) {
        privateMethods.append("        return client.sendAsync(").append(buildHelperName).append("(").append(forwardArgs)
                .append("), ").append(responseCodec).append(".BODY_HANDLER)\n")
                .append("                .thenApply(_res -> {\n")
                .append("                    try {\n")
                .append("                        return ").append(parseHelperName).append("(_res);\n")
                .append("                    } catch (IOException e) {\n")
                .append("                        throw new CompletionException(e);\n")
                .append("                    }\n")
                .append("                });\n    }\n");
    } else {
        privateMethods.append("        return client.sendAsync(").append(buildHelperName).append("(").append(forwardArgs)
                .append("), HttpResponse.BodyHandlers.ofString());\n    }\n");
    }

    privateMethods.append("\n    private HttpRequest ").append(buildHelperName).append("(")
            .append(String.join(", ", params)).append(") {\n");
    if (cachedRequestExpr != null) {
        privateMethods.append("        return ").append(cachedRequestExpr).append(";\n");
    } else if (lazyRequestField != null) {
        privateMethods.append("        HttpRequest _req = ").append(lazyRequestField).append(";\n")
                .append("        if (_req != null) return _req;\n")
                .append(requestCode.toString().replace("return new FastRequest(", "_req = new FastRequest("))
                .append("        ").append(lazyRequestField).append(" = _req;\n")
                .append("        return _req;\n");
    } else {
        privateMethods.append(requestCode);
    }
    privateMethods.append("    }\n");

    if (typedResponse) {
        privateMethods.append("\n    private static ").append(responseType).append(" ").append(parseHelperName)
                .append("(HttpResponse<Object> _res) throws IOException {\n")
                .append("""
                                if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
                                    throw new IOException("HTTP " + _res.statusCode());
                                }
                                Object _body = _res.body();
                        """)
                .append("        if (_body instanceof ").append(responseType).append(" _r) return _r;\n")
                .append("""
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
                        """)
                .append("            var _result = ").append(responseCodec).append(".readJson(_json);\n")
                .append("            _json.finish();\n")
                .append("            return _result;\n")
                .append("""
                                } catch (IllegalArgumentException | ArithmeticException e) {
                                    throw new IOException("Invalid JSON response", e);
                                }
                            }
                        """);
    }

    return new EndpointFlags(usesQueryEncoderInUrl || !queryParameters.isEmpty() || hasFragmentParams,
            usesFormBuffer, usesJsonBuffer);
}

private static boolean containsIdentifier(CharSequence text, String id) {
    String s = text.toString();
    int idx = 0;
    while ((idx = s.indexOf(id, idx)) >= 0) {
        boolean startOk = idx == 0 || !Character.isJavaIdentifierPart(s.charAt(idx - 1));
        int end = idx + id.length();
        boolean endOk = end == s.length() || !Character.isJavaIdentifierPart(s.charAt(end));
        if (startOk && endOk) return true;
        idx = end;
    }
    return false;
}

private static void appendFragmentCode(StringBuilder out, String fragment,
                                       Set<String> declaredVariables,
                                       Map<String, String> fieldParameters,
                                       Set<String> fragmentParamSet) {
    if (!VARIABLE.matcher(fragment).find()) {
        out.append("        _url.append(").append(literal(fragment)).append(");\n");
        return;
    }
    if (fragmentParamSet.isEmpty()) {
        out.append("        _url.append(").append(template(fragment, true)).append(");\n");
        return;
    }
    String body = fragment.substring(1);
    var fm = VARIABLE.matcher(body);
    var writes = new ArrayList<String>();
    int pos = 0;
    while (fm.find()) {
        if (fm.start() > pos) {
            writes.add("_url.append(" + literal((pos == 0 ? "#" : "") + body.substring(pos, fm.start())) + ");");
        } else if (pos == 0) {
            writes.add("_url.append('#');");
        }
        String varName = fm.group(1);
        if (!declaredVariables.contains(varName)) {
            writes.add("appendQueryValue(_url, " + fieldParameters.get(varName) + ");");
        } else {
            writes.add("appendQueryValue(_url, variable(" + literal(varName) + "));");
        }
        pos = fm.end();
    }
    if (pos < body.length()) {
        writes.add("_url.append(" + literal(body.substring(pos)) + ");");
    }
    String condition = String.join(" != null && ", fragmentParamSet) + " != null";
    out.append("        if (").append(condition).append(") {\n")
            .append(String.join("\n", writes).indent(12))
            .append("        }\n");
}

private static String instanceVarField(String varName, Map<String, String> instanceVarFields,
                                       Set<String> fieldNames, StringBuilder privateFields) {
    return instanceVarFields.computeIfAbsent(varName, key -> {
        String base = (SourceVersion.isIdentifier(key) && !SourceVersion.isKeyword(key)
                ? key : identifier(key)) + "Var";
        String field = unique(base, fieldNames);
        privateFields.append("\n    private final String ").append(field).append(";\n");
        return field;
    });
}

private static void compileJsonBody(String body, List<String> writes, List<String> params,
                                    List<String> paramList, Set<String> paramNames,
                                    Map<String, String> fieldParameters,
                                    Set<String> instanceVariables,
                                    Map<String, String> instanceVarFields,
                                    Set<String> fieldNames,
                                    StringBuilder privateFields) {
    int n = body.length();
    boolean inString = false;
    boolean escaped = false;
    var lit = new StringBuilder();
    for (int i = 0; i < n; ) {
        char c = body.charAt(i);
        if (!inString && c == '"') {
            var m = VARIABLE.matcher(body);
            if (m.region(i + 1, n).lookingAt() && m.end() < n && body.charAt(m.end()) == '"') {
                flushJsonLiteral(lit, writes);
                String varName = m.group(1);
                boolean isInstance = instanceVariables.contains(varName);
                String expr = isInstance
                        ? instanceVarField(varName, instanceVarFields, fieldNames, privateFields)
                        : registerParam(varName, params, paramList, paramNames, fieldParameters);
                int afterQuote = m.end() + 1;
                int ws = afterQuote;
                while (ws < n && body.charAt(ws) <= ' ') ws++;
                boolean isObjectKey = ws < n && body.charAt(ws) == ':';
                if (isObjectKey && !isInstance) {
                    writes.add("        _jbuf.appendJsonString(Objects.requireNonNull(" + expr + "));\n");
                } else {
                    writes.add("        _jbuf.appendJsonString(" + expr + ");\n");
                }
                i = afterQuote;
                continue;
            }
            inString = true;
            lit.append(c);
            i++;
            continue;
        }
        if (c == '{' && i + 1 < n && body.charAt(i + 1) == '{') {
            var m = VARIABLE.matcher(body);
            if (m.region(i, n).lookingAt()) {
                flushJsonLiteral(lit, writes);
                String varName = m.group(1);
                boolean isInstance = instanceVariables.contains(varName);
                String expr = isInstance
                        ? instanceVarField(varName, instanceVarFields, fieldNames, privateFields)
                        : registerParam(varName, params, paramList, paramNames, fieldParameters);
                if (inString) {
                    escaped = false;
                    writes.add("        _jbuf.appendJsonStringContent("
                               + (isInstance ? expr : "Objects.requireNonNull(" + expr + ")") + ");\n");
                } else {
                    writes.add("        _jbuf.appendJsonRaw(" + expr + ");\n");
                }
                i = m.end();
                continue;
            }
        }
        if (inString) {
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                inString = false;
            }
        }
        lit.append(c);
        i++;
    }
    flushJsonLiteral(lit, writes);
}

private static void flushJsonLiteral(StringBuilder lit, List<String> writes) {
    if (lit.isEmpty()) return;
    String text = lit.toString();
    lit.setLength(0);
    boolean ascii = text.chars().allMatch(c -> c < 128);
    writes.add("        _jbuf." + (ascii ? "appendAscii(" : "appendUtf8(") + literal(text) + ");\n");
}

private static String appendDefaultUri(StringBuilder privateFields, StringBuilder ctorInits,
                                       Set<String> fieldNames, String methodName,
                                       String uriField, String baseUrl, boolean instanceUrl,
                                       List<String> fixedFields, String fragment) {
    if (fixedFields.isEmpty() && fragment.isEmpty()) return uriField;
    String suffix = (fixedFields.isEmpty() ? "" : "?" + String.join("&", fixedFields)) + fragment;
    String checkUrl = (instanceUrl ? "https://example.invalid" : baseUrl) + suffix;
    try {
        URI.create(checkUrl);
    } catch (IllegalArgumentException invalidLiteral) {
        return null;
    }
    if (instanceUrl) {
        String field = unique(methodName + "UriWithoutArguments", fieldNames);
        privateFields.append("\n    private final URI ").append(field).append(";\n");
        ctorInits.append("        this.").append(field).append(" = URI.create(")
                .append(template(baseUrl, true)).append(" + ").append(literal(suffix)).append(");\n");
        return field;
    }
    String field = unique(uriField + "_WITHOUT_ARGUMENTS", fieldNames);
    privateFields.append("\n    private static final URI ").append(field).append(" = URI.create(")
            .append(literal(baseUrl + suffix)).append(");\n");
    return field;
}

private static String queryField(String field, boolean isFirstField,
                                 boolean[] afterUnconditional, boolean[] usesBaseLen,
                                 List<String> params, List<String> paramList,
                                 Set<String> paramNames, Map<String, String> fieldParameters,
                                 Set<String> queryParamSet, Set<String> instanceVariables,
                                 Map<String, String> instanceVarFields, Set<String> fieldNames,
                                 StringBuilder privateFields) {
    var matcher = VARIABLE.matcher(field);
    var writes = new ArrayList<String>();
    var arguments = new LinkedHashSet<String>();
    String firstLiteral = null;
    int end = 0;
    boolean firstChunk = true;
    while (matcher.find()) {
        if (matcher.start() > end) {
            String chunk = field.substring(end, matcher.start());
            if (firstChunk) {
                firstLiteral = chunk;
            } else {
                writes.add("_url.append(" + literal(chunk) + ");");
            }
        }
        firstChunk = false;
        String varName = matcher.group(1);
        if (instanceVariables.contains(varName)) {
            String vf = instanceVarField(varName, instanceVarFields, fieldNames, privateFields);
            writes.add("appendQueryValue(_url, " + vf + ");");
        } else {
            String parameter = registerParam(varName, params, paramList, paramNames, fieldParameters);
            queryParamSet.add(parameter);
            arguments.add(parameter);
            writes.add("appendQueryValue(_url, " + parameter + ");");
        }
        end = matcher.end();
    }
    if (end < field.length() || (firstChunk && firstLiteral == null)) {
        String tail = field.substring(end);
        if (firstChunk) {
            firstLiteral = tail;
        } else {
            writes.add("_url.append(" + literal(tail) + ");");
        }
    }

    if (isFirstField || afterUnconditional[0]) {
        char sep = isFirstField ? '?' : '&';
        if (firstLiteral != null) {
            writes.addFirst("_url.append(" + literal(sep + firstLiteral) + ");");
        } else {
            writes.addFirst("_url.append('" + sep + "');");
        }
    } else {
        usesBaseLen[0] = true;
        if (firstLiteral != null) {
            writes.addFirst("_url.append(_url.length() == _baseLen ? "
                            + literal("?" + firstLiteral) + " : " + literal("&" + firstLiteral) + ");");
        } else {
            writes.addFirst("_url.append(_url.length() == _baseLen ? '?' : '&');");
        }
    }

    if (arguments.isEmpty()) {
        afterUnconditional[0] = true;
        return String.join("\n", writes).indent(8);
    }
    String stripped = VARIABLE.matcher(field).replaceAll("");
    String condition = String.join(" != null && ", arguments) + " != null";
    if (stripped.isEmpty()) {
        if (arguments.size() == 1) {
            String p = arguments.iterator().next();
            condition = p + " != null && !" + p + ".isEmpty()";
        } else {
            condition += " && !(" + String.join(".isEmpty() && ", arguments) + ".isEmpty())";
        }
    }
    return "        if (" + condition + ") {\n" + String.join("\n", writes).indent(12) + "        }\n";
}

private static String formField(String field, boolean isFirstField, boolean[] afterUnconditional,
                                List<String> params, List<String> paramList,
                                Set<String> paramNames, Map<String, String> fieldParameters,
                                Set<String> formParamSet, Set<String> instanceVariables,
                                Map<String, String> instanceVarFields, Set<String> formInstanceVarFields,
                                Set<String> fieldNames, StringBuilder privateFields) {
    var matcher = VARIABLE.matcher(field);
    var writes = new ArrayList<String>();
    var arguments = new LinkedHashSet<String>();
    String firstLiteral = null;
    int end = 0;
    boolean firstChunk = true;
    while (matcher.find()) {
        if (matcher.start() > end) {
            String chunk = field.substring(end, matcher.start());
            if (firstChunk) {
                firstLiteral = chunk;
            } else {
                writes.add(formLiteralWrite(chunk));
            }
        }
        firstChunk = false;
        String varName = matcher.group(1);
        if (instanceVariables.contains(varName)) {
            String vf = instanceVarField(varName, instanceVarFields, fieldNames, privateFields);
            formInstanceVarFields.add(vf);
            writes.add("_form.appendValue(" + vf + ");");
        } else {
            String parameter = registerParam(varName, params, paramList, paramNames, fieldParameters);
            formParamSet.add(parameter);
            arguments.add(parameter);
            writes.add("_form.appendValue(" + parameter + ");");
        }
        end = matcher.end();
    }
    if (end < field.length() || (firstChunk && firstLiteral == null)) {
        String tail = field.substring(end);
        if (firstChunk) {
            firstLiteral = tail;
        } else {
            writes.add(formLiteralWrite(tail));
        }
    }

    if (isFirstField) {
        if (firstLiteral != null && !firstLiteral.isEmpty()) {
            writes.addFirst(formLiteralWrite(firstLiteral));
        }
    } else if (afterUnconditional[0]) {
        if (firstLiteral != null) {
            writes.addFirst(formLiteralWrite("&" + firstLiteral));
        } else {
            writes.addFirst("_form.appendByte('&');");
        }
    } else {
        if (firstLiteral != null && !firstLiteral.isEmpty() && firstLiteral.chars().allMatch(c -> c < 128)) {
            writes.addFirst("_form.appendAscii(_form.length() == 0 ? "
                            + literal(firstLiteral) + " : " + literal("&" + firstLiteral) + ");");
        } else {
            if (firstLiteral != null && !firstLiteral.isEmpty()) {
                writes.addFirst(formLiteralWrite(firstLiteral));
            }
            writes.addFirst("if (_form.length() > 0) _form.appendByte('&');");
        }
    }

    if (arguments.isEmpty()) {
        if (!field.isEmpty()) afterUnconditional[0] = true;
        return String.join("\n", writes).indent(8);
    }
    String stripped = VARIABLE.matcher(field).replaceAll("");
    String condition = String.join(" != null && ", arguments) + " != null";
    if (stripped.isEmpty()) {
        if (arguments.size() == 1) {
            String p = arguments.iterator().next();
            condition = p + " != null && !" + p + ".isEmpty()";
        } else {
            condition += " && !(" + String.join(".isEmpty() && ", arguments) + ".isEmpty())";
        }
    }
    return "        if (" + condition + ") {\n" + String.join("\n", writes).indent(12) + "        }\n";
}

private static String formLiteralWrite(String text) {
    boolean ascii = text.chars().allMatch(c -> c < 128);
    return (ascii ? "_form.appendAscii(" : "_form.appendUtf8(") + literal(text) + ");";
}

private static String registerParam(String variable, List<String> params, List<String> paramList,
                                    Set<String> paramNames, Map<String, String> fieldParameters) {
    String base = SourceVersion.isIdentifier(variable) && !SourceVersion.isKeyword(variable)
            ? variable : identifier(variable);
    return fieldParameters.computeIfAbsent(variable, key -> {
        String name = unique(base, paramNames);
        params.add("String " + name);
        paramList.add(name);
        return name;
    });
}

private static void appendResponse(String className, StringBuilder java, List<ResponseRecord> responses,
                                   String name, String methodName) {
    var root = responses.stream().filter(response -> response.name() == null).toList();
    if (root.size() != 1) {
        throw new IllegalArgumentException("Expected one unnamed @response for " + methodName);
    }
    java.append("\n    public record ").append(name).append("(")
            .append(root.getFirst().components()).append(") {");
    if (responses.size() > 1) {
        java.append('\n');
        var nestedNames = new HashSet<>(RESERVED_TYPE_NAMES);
        nestedNames.add(className);
        nestedNames.add(name);
        for (ResponseRecord response : responses) {
            if (response.name() == null) {
                continue;
            }
            if (!nestedNames.add(response.name())) {
                throw new IllegalArgumentException("Duplicate or reserved @response record: " + response.name());
            }
            java.append("        public record ").append(response.name()).append("(")
                    .append(response.components()).append(") {}\n");
        }
        java.append("    ");
    }
    java.append("}\n");
}

private static String responseParser() throws IOException {
    Path source = resolveScriptSource();
    // Copy the cursor implementation shared with the annotation reader.
    String script = Files.readString(source);
    int marker = script.indexOf("\nprivate static class ResponseJson {");
    int end = marker < 0 ? -1 : script.indexOf("\nprivate static final class ResponseExample", marker + 1);
    if (marker < 0 || end < 0) {
        throw new IllegalStateException("Could not locate ResponseJson in " + source);
    }
    return "\n" + script.substring(marker + 1, end).stripTrailing()
            .replaceFirst("class ResponseJson", "final class ResponseJson").indent(4);
}

private static Path resolveScriptSource() {
    String launcherSource = System.getProperty("jdk.launcher.sourcefile");
    if (launcherSource != null) {
        return Path.of(launcherSource);
    }
    Path cwd = Path.of("BuildClientApi.java");
    if (Files.isRegularFile(cwd)) {
        return cwd;
    }
    try {
        var codeSource = MethodHandles.lookup().lookupClass().getProtectionDomain().getCodeSource();
        if (codeSource != null && codeSource.getLocation() != null) {
            Path dir = Path.of(codeSource.getLocation().toURI());
            for (Path cur = dir; cur != null; cur = cur.getParent()) {
                Path candidate = cur.resolve("BuildClientApi.java");
                if (Files.isRegularFile(candidate)) return candidate;
            }
        }
    } catch (Exception ignored) {
    }
    return cwd;
}

private record JsonType(String recordType, String codecType, String expr, JsonType element) {
    boolean isList() {
        return element != null;
    }
}

private record FieldSpec(String key, String keyConst, String local, String readExpr, boolean fastKey) {
}

private static boolean isSimpleAsciiKey(String key) {
    for (int i = 0; i < key.length(); i++) {
        char c = key.charAt(i);
        if (c < 0x20 || c >= 0x7F || c == '"' || c == '\\') return false;
    }
    return true;
}

private static void appendJsonResponse(String className, StringBuilder publicRecords,
                                       StringBuilder privateCodecs,
                                       Set<String> topLevelTypeNames,
                                       String name, String codecName, Map<String, Object> sample,
                                       Map<String, SharedShape> sharedShapes, boolean withBodyHandler) {
    var nestedRecords = new StringBuilder();
    var nestedNames = new HashSet<>(RESERVED_TYPE_NAMES);
    nestedNames.add(className);
    nestedNames.add(name);
    sharedShapes.values().forEach(shape -> nestedNames.add(shape.name()));
    appendJsonRecord(publicRecords, nestedRecords, privateCodecs, nestedNames, topLevelTypeNames,
            name, name, name, codecName, sample, sharedShapes, withBodyHandler, false);
}

private static void appendJsonRecord(StringBuilder publicRecords, StringBuilder nestedRecords,
                                     StringBuilder privateCodecs, Set<String> nestedNames,
                                     Set<String> topLevelTypeNames, String rootName, String name,
                                     String qualifiedName, String codecName, Map<String, Object> sample,
                                     Map<String, SharedShape> sharedShapes, boolean withBodyHandler,
                                     boolean isNested) {
    var childNested = isNested ? new StringBuilder() : nestedRecords;
    var childCodecs = new StringBuilder();
    var components = new ArrayList<String>();
    var locals = new ArrayList<String>();
    var declarations = new ArrayList<String>();
    var unorderedParams = new ArrayList<String>();
    unorderedParams.add("ResponseJson json");
    var keyConsts = new ArrayList<String>();
    var fieldSpecs = new ArrayList<FieldSpec>();
    var listHelpers = new StringBuilder();
    int[] listCounter = {0};
    var cases = new LinkedHashMap<Integer, List<String>>();
    var fields = new HashSet<>(Set.of("clone", "finalize", "getClass", "hashCode",
            "notify", "notifyAll", "toString", "wait"));
    String indent = "    ";
    sample.forEach((key, example) -> {
        int idx = components.size();
        String field = unique(identifier(key.replaceAll("([a-z0-9])([A-Z])", "$1 $2")), fields);
        JsonType type = jsonType(childNested, childCodecs, nestedNames, topLevelTypeNames,
                rootName, capitalize(field), example, sharedShapes);
        String local = "field" + idx;
        String keyConst = "KEY_" + idx;
        boolean fastKey = isSimpleAsciiKey(key);
        String readExpr = type.isList()
                ? emitListHelper(listHelpers, type, indent + "    ", listCounter) + "(json)"
                : type.expr();
        components.add(type.recordType() + " " + field);
        locals.add(local);
        declarations.add(type.codecType() + " " + local + " = null;");
        unorderedParams.add(type.codecType() + " " + local);
        if (fastKey) {
            keyConsts.add("private static final byte[] " + keyConst + " = "
                          + literal("\"" + key + "\":") + ".getBytes(StandardCharsets.US_ASCII);");
        } else {
            keyConsts.add("private static final byte[] " + keyConst + " = "
                          + literal(key) + ".getBytes(StandardCharsets.UTF_8);");
        }
        fieldSpecs.add(new FieldSpec(key, keyConst, local, readExpr, fastKey));
        String matchCall = fastKey
                ? "json.keyEqualsToken(" + keyConst + ", " + literal(key) + ")"
                : "json.keyEquals(" + keyConst + ", " + literal(key) + ")";
        cases.computeIfAbsent(key.hashCode(), ignored -> new ArrayList<>())
                .add("if (" + matchCall + ") {\n"
                     + indent + "                        " + local + " = " + readExpr + ";\n"
                     + indent + "                        continue;\n"
                     + indent + "                    }");
    });

    if (isNested) {
        nestedRecords.append("        public record ").append(name).append("(")
                .append(String.join(", ", components)).append(") {}\n")
                .append(childNested);
    } else if (nestedRecords.isEmpty()) {
        publicRecords.append("\n    public record ").append(name).append("(")
                .append(String.join(", ", components)).append(") {}\n");
    } else {
        publicRecords.append("\n    public record ").append(name).append("(")
                .append(String.join(", ", components)).append(") {\n")
                .append(nestedRecords)
                .append("    }\n");
    }

    privateCodecs.append('\n').append(indent).append("private static final class ").append(codecName).append(" {\n");
    for (String keyConst : keyConsts) {
        privateCodecs.append(indent).append("    ").append(keyConst).append('\n');
    }
    if (withBodyHandler) {
        privateCodecs.append(indent).append("    private static final HttpResponse.BodyHandler<Object> BODY_HANDLER =\n")
                .append(indent).append("            info -> info.statusCode() >= 200 && info.statusCode() < 300\n")
                .append(indent).append("                    ? new BodySub(info.headers())\n")
                .append(indent).append("                    : HttpResponse.BodySubscribers.replacing(null);\n")
                .append(indent).append("    private static final class BodySub extends JsonBodySubscriber {\n")
                .append(indent).append("        BodySub(HttpHeaders headers) {\n")
                .append(indent).append("            super(headers);\n")
                .append(indent).append("        }\n")
                .append(indent).append("        @Override\n")
                .append(indent).append("        public void onComplete() {\n")
                .append(indent).append("            try {\n")
                .append(indent).append("                var json = toJson();\n")
                .append(indent).append("                var parsed = readJson(json);\n")
                .append(indent).append("                json.finish();\n")
                .append(indent).append("                complete(parsed);\n")
                .append(indent).append("            } catch (IllegalArgumentException | ArithmeticException e) {\n")
                .append(indent).append("                complete(new ParseFailure(e));\n")
                .append(indent).append("            } catch (Throwable t) {\n")
                .append(indent).append("                completeExceptionally(t);\n")
                .append(indent).append("            }\n")
                .append(indent).append("        }\n")
                .append(indent).append("    }\n")
                .append(indent).append("    private static ").append(qualifiedName)
                .append(" readJson(ResponseJson json) {\n")
                .append(indent).append("        json.expect('{');\n")
                .append(indent).append("        return readJsonBody(json);\n")
                .append(indent).append("    }\n");
    }
    privateCodecs.append(indent).append("    private static ").append(qualifiedName)
            .append(" readJsonBody(ResponseJson json) {\n");
    for (String declaration : declarations) {
        privateCodecs.append(indent).append("        ").append(declaration).append('\n');
    }

    boolean hasFastKeys = fieldSpecs.stream().anyMatch(FieldSpec::fastKey);
    privateCodecs.append(indent).append("        if (!json.take('}')) {\n");
    if (hasFastKeys) {
        privateCodecs.append(indent).append("            boolean more = true;\n");
        boolean first = true;
        for (FieldSpec spec : fieldSpecs) {
            if (!spec.fastKey()) continue;
            privateCodecs.append(indent).append("            if (")
                    .append(first ? "" : "more && ")
                    .append("json.matchKey(").append(spec.keyConst()).append(")) {\n")
                    .append(indent).append("                ").append(spec.local()).append(" = ")
                    .append(spec.readExpr()).append(";\n")
                    .append(indent).append("                more = json.more('}');\n")
                    .append(indent).append("            }\n");
            first = false;
        }
        privateCodecs.append(indent).append("            if (more) return readJsonUnordered(json, ")
                .append(String.join(", ", locals)).append(");\n")
                .append(indent).append("        }\n")
                .append(indent).append("        return new ").append(qualifiedName).append("(")
                .append(String.join(", ", locals)).append(");\n")
                .append(indent).append("    }\n");

        privateCodecs.append(indent).append("    private static ").append(qualifiedName).append(" readJsonUnordered(")
                .append(String.join(", ", unorderedParams)).append(") {\n")
                .append(indent).append("        do {\n")
                .append(indent).append("            int hash = json.nextKeyHash();\n")
                .append(indent).append("            switch (hash) {\n");
        cases.forEach((hash, branches) -> {
            privateCodecs.append(indent).append("                case ").append(hash).append(" -> {\n");
            for (String branch : branches) {
                privateCodecs.append(indent).append("                    ").append(branch).append('\n');
            }
            privateCodecs.append(indent).append("                }\n");
        });
        privateCodecs.append(indent).append("            }\n")
                .append(indent).append("            json.skipValue();\n")
                .append(indent).append("        } while (json.more('}'));\n")
                .append(indent).append("        return new ").append(qualifiedName).append("(")
                .append(String.join(", ", locals)).append(");\n")
                .append(indent).append("    }\n");
    } else {
        privateCodecs.append(indent).append("            do {\n")
                .append(indent).append("                int hash = json.nextKeyHash();\n")
                .append(indent).append("                switch (hash) {\n");
        cases.forEach((hash, branches) -> {
            privateCodecs.append(indent).append("                    case ").append(hash).append(" -> {\n");
            for (String branch : branches) {
                privateCodecs.append(indent).append("                        ")
                        .append(branch.replace("\n" + indent + "                    ", "\n" + indent + "                        "))
                        .append('\n');
            }
            privateCodecs.append(indent).append("                    }\n");
        });
        privateCodecs.append(indent).append("                }\n")
                .append(indent).append("                json.skipValue();\n")
                .append(indent).append("            } while (json.more('}'));\n")
                .append(indent).append("        }\n")
                .append(indent).append("        return new ").append(qualifiedName).append("(")
                .append(String.join(", ", locals)).append(");\n")
                .append(indent).append("    }\n");
    }
    privateCodecs.append(listHelpers);
    privateCodecs.append(indent).append("}\n");
    privateCodecs.append(childCodecs);
}

private static String emitListHelper(StringBuilder out, JsonType listType, String indent, int[] counter) {
    JsonType elem = listType.element();
    String elemRead = elem.isList()
            ? emitListHelper(out, elem, indent, counter) + "(json)"
            : elem.expr();
    String helper = "readList" + (counter[0]++);
    out.append(indent).append("private static ").append(listType.codecType()).append(' ').append(helper)
            .append("(ResponseJson json) {\n")
            .append(indent).append("    if (!json.take('[')) return json.<").append(listType.codecType()).append(">expectNull();\n")
            .append(indent).append("    if (json.take(']')) return List.of();\n")
            .append(indent).append("    int firstStart = json.position;\n")
            .append(indent).append("    ").append(elem.codecType()).append(" first = ").append(elemRead).append(";\n")
            .append(indent).append("    if (!json.more(']')) return Collections.singletonList(first);\n")
            .append(indent).append("    int itemBytes = Math.max(2, json.position - firstStart);\n")
            .append(indent).append("    int est = Math.min(512, Math.max(4, (json.remaining() / itemBytes) + 4));\n")
            .append(indent).append("    var list = new ArrayList<").append(elem.codecType()).append(">(est);\n")
            .append(indent).append("    list.add(first);\n")
            .append(indent).append("    do {\n")
            .append(indent).append("        list.add(").append(elemRead).append(");\n")
            .append(indent).append("    } while (json.more(']'));\n")
            .append(indent).append("    return list;\n")
            .append(indent).append("}\n");
    return helper;
}

private static JsonType jsonType(StringBuilder nestedRecords, StringBuilder privateCodecs,
                                 Set<String> nestedNames, Set<String> topLevelTypeNames,
                                 String rootName, String label, Object sample,
                                 Map<String, SharedShape> sharedShapes) {
    return switch (sample) {
        case Map<?, ?> raw -> {
            Map<String, Object> object = ResponseExample.fields(raw);
            SharedShape shared = sharedShapes.get(shapeSignature(object));
            if (shared != null) {
                yield new JsonType(shared.name(), shared.name(),
                        "json.take('{') ? " + shared.codecName() + ".readJsonBody(json) : json.<" + shared.name() + ">expectNull()", null);
            }
            String name = unique(label, nestedNames);
            String qualifiedName = rootName + "." + name;
            String childCodec = unique(rootName + name + "Codec", topLevelTypeNames);
            appendJsonRecord(nestedRecords, nestedRecords, privateCodecs, nestedNames, topLevelTypeNames,
                    rootName, name, qualifiedName, childCodec, object, sharedShapes, false, true);
            yield new JsonType(name, qualifiedName,
                    "json.take('{') ? " + childCodec + ".readJsonBody(json) : json.<" + qualifiedName + ">expectNull()", null);
        }
        case List<?> list -> {
            if (list.size() != 1 || list.getFirst() == null) {
                throw new IllegalArgumentException("Use one non-null array example for " + label);
            }
            JsonType element = jsonType(nestedRecords, privateCodecs, nestedNames, topLevelTypeNames,
                    rootName, label, list.getFirst(), sharedShapes);
            yield new JsonType("List<" + element.recordType() + ">", "List<" + element.codecType() + ">", null, element);
        }
        case String ignored -> new JsonType("String", "String", "json.nullableString()", null);
        case Boolean ignored -> new JsonType("Boolean", "Boolean", "json.nullableBool()", null);
        case java.math.BigDecimal number -> number.scale() <= 0 && number.precision() - number.scale() < 19
                ? new JsonType("Long", "Long", "json.nullableLong()", null)
                : new JsonType("java.math.BigDecimal", "java.math.BigDecimal", "json.nullableDecimal()", null);
        case null -> new JsonType("Object", "Object", "json.nullableRaw()", null);
        default -> throw new IllegalArgumentException("Unsupported JSON example for " + label);
    };
}

private static class ResponseJson {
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

private static final class ResponseExample extends ResponseJson {
    ResponseExample(String input) {
        super(input.getBytes(StandardCharsets.UTF_8));
    }

    Map<String, Object> object() {
        var result = fields(value());
        whitespace();
        if (position != limit) throw invalid();
        return result;
    }

    private Object value() {
        whitespace();
        if (position == limit) throw invalid();
        return switch (input[position]) {
            case '{' -> readObject();
            case '[' -> array();
            case '"' -> string();
            case 't' -> keyword("true", true);
            case 'f' -> keyword("false", false);
            case 'n' -> keyword("null", null);
            default -> number();
        };
    }

    private Map<String, Object> readObject() {
        expect('{');
        var fields = new LinkedHashMap<String, Object>();
        if (take('}')) return fields;
        do {
            String key = string();
            expect(':');
            if (fields.containsKey(key)) throw invalid();
            fields.put(key, value());
        } while (take(','));
        expect('}');
        return fields;
    }

    private List<Object> array() {
        expect('[');
        var items = new ArrayList<>();
        if (take(']')) return items;
        do {
            items.add(value());
        } while (take(','));
        expect(']');
        return items;
    }

    static Map<String, Object> fields(Object value) {
        if (!(value instanceof Map<?, ?> fields)) throw new IllegalArgumentException("Expected JSON object");
        @SuppressWarnings("unchecked")
        var result = (Map<String, Object>) fields;
        return result;
    }
}

private static String template(String value, boolean url) {
    var expressions = new ArrayList<String>();
    var matcher = VARIABLE.matcher(value);
    int end = 0;
    int authorityEnd = authorityEnd(value);
    while (matcher.find()) {
        if (end < matcher.start()) {
            expressions.add(literal(value.substring(end, matcher.start())));
        }
        String expression = "variable(" + literal(matcher.group(1)) + ")";
        boolean component = url && matcher.start() >= authorityEnd
                            && (authorityEnd > 0 || end > 0 || matcher.start() > 0);
        expressions.add(component ? "encode(" + expression + ").replace(\"+\", \"%20\")" : expression);
        end = matcher.end();
    }
    if (end < value.length() || expressions.isEmpty()) {
        expressions.add(literal(value.substring(end)));
    }
    return String.join(" + ", expressions);
}

private static String identifier(String label) {
    var name = new StringBuilder();
    for (String word : label.split("[^a-zA-Z0-9]+")) {
        if (word.isEmpty()) {
            continue;
        }
        String lower = word.toLowerCase(Locale.ROOT);
        name.append(name.isEmpty() ? lower : Character.toUpperCase(lower.charAt(0)) + lower.substring(1));
    }
    if (name.isEmpty() || !Character.isJavaIdentifierStart(name.charAt(0)) || SourceVersion.isKeyword(name)) {
        name.insert(0, '_');
    }
    return name.toString();
}

private static String unique(String base, Set<String> used) {
    String name = base;
    for (int suffix = 2; !used.add(name); suffix++) {
        name = base + suffix;
    }
    return name;
}

private static String capitalize(String name) {
    return Character.toUpperCase(name.charAt(0)) + name.substring(1);
}

private static String literal(String value) {
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\t", "\\t").replace("\r", "\\r").replace("\n", "\\n") + "\"";
}