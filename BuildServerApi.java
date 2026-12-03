import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import javax.lang.model.SourceVersion;

private static final Pattern REQUEST = Pattern.compile("([A-Z]+)\\s+(.+?)(?:\\s+HTTP/\\S+)?");
private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([\\w.-]+)\\s*}}");
private static final Pattern RESPONSE_TAG = Pattern.compile("@response(?:\\s+(.*))?");
private static final Pattern JSON_TOKEN = Pattern.compile(VARIABLE.pattern()
        + "|\"(?:[^\"\\\\\\x00-\\x1f]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*\""
        + "|[{}\\[\\]:,]|true|false|null|-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
private static final String FORM = "application/x-www-form-urlencoded";
private static final Set<String> OBJECT_METHODS = Set.of(
        "clone", "finalize", "getClass", "hashCode", "notify", "notifyAll", "toString", "wait");

private record Template(String prefix, String variable, String suffix) {
    boolean fixed() {
        return variable == null;
    }
}

private record RequestField(String name, Template value) {
}

private record Capture(String name, int index, boolean repeated) {
}

private record ResponseTemplate(List<String> literals, List<String> variables) {
    String handlerType(Endpoint endpoint) {
        return variables.isEmpty() ? "void" : endpoint.responseType();
    }
}

private record Endpoint(String name, String method, String path, List<RequestField> headers,
                        List<RequestField> query, List<RequestField> form, Template body, ResponseTemplate response) {
    String requestType() {
        return capitalize(name) + "Request";
    }

    String responseType() {
        return capitalize(name) + "Response";
    }
}

void main(String[] args) throws IOException {
    if (args.length < 1 || args.length > 2) {
        throw new IllegalArgumentException("Usage: java BuildServerApi.java <file.http> [output-directory]");
    }
    String input = args[0].startsWith("--") ? args[0].substring(2) : args[0];
    Path source = Path.of(input);
    String filename = source.getFileName().toString();
    if (!filename.endsWith(".http") || filename.length() == 5) {
        throw new IllegalArgumentException("Input must be a named .http file: " + source);
    }
    String stem = filename.substring(0, filename.length() - 5);
    String className = capitalize(SourceVersion.isIdentifier(stem) && !SourceVersion.isKeyword(stem)
            ? stem : identifier(stem));
    if (!className.endsWith("Server")) {
        className += "Server";
    }
    Path output = Path.of(args.length == 2 ? args[1] : ".").resolve(className + ".java");
    Files.writeString(output, generate(className, parse(Files.readString(source))));
    IO.println(output);
}

private static List<Endpoint> parse(String source) {
    var endpoints = new ArrayList<Endpoint>();
    var names = new HashSet<String>();
    var routes = new HashSet<List<String>>();
    String[] sections = source.replaceFirst("^\\uFEFF", "").split("(?m)^###", -1);
    for (int section = 0; section < sections.length; section++) {
        String[] lines = sections[section].split("\\R", -1);
        String title = section == 0 ? "" : lines[0].strip();
        int index = section == 0 ? 0 : 1;
        try {
            ResponseTemplate response = null;
            while (index < lines.length && isPreamble(lines[index].strip())) {
                var tag = RESPONSE_TAG.matcher(uncomment(lines[index++]));
                if (!tag.matches()) continue;
                if (response != null) throw new IllegalArgumentException("Duplicate @response");
                String json = tag.group(1);
                if (json == null) {
                    response = new ResponseTemplate(List.of(), List.of());
                } else {
                    var body = new StringBuilder(json);
                    int depth = jsonDepth(json);
                    while (depth > 0 && index < lines.length) {
                        String next = uncomment(lines[index++]);
                        body.append('\n').append(next);
                        depth += jsonDepth(next);
                    }
                    response = new JsonResponseParser(body.toString()).parse();
                }
            }
            if (index == lines.length) {
                if (response != null) throw new IllegalArgumentException("Expected a request after @response");
                continue;
            }
            Endpoint endpoint = parseEndpoint(title, lines, index, names, response);
            if (!routes.add(List.of(endpoint.method(), endpoint.path()))) {
                throw new IllegalArgumentException("Duplicate route " + endpoint.method() + " " + endpoint.path());
            }
            endpoints.add(endpoint);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Section " + (section + 1) + ": " + e.getMessage(), e);
        }
    }
    if (endpoints.isEmpty()) {
        throw new IllegalArgumentException("Expected at least one HTTP request");
    }
    return endpoints;
}

private static Endpoint parseEndpoint(String title, String[] lines, int index, Set<String> names,
                                      ResponseTemplate response) {
    var request = REQUEST.matcher(lines[index++].strip());
    if (!request.matches()) {
        throw new IllegalArgumentException("Expected an HTTP request");
    }
    String method = request.group(1);
    String target = request.group(2);
    int question = target.indexOf('?');
    String route = question < 0 ? target : target.substring(0, question);
    var uri = URI.create(route);
    if (target.indexOf('#') >= 0 || uri.isOpaque()
            || (uri.isAbsolute() && (uri.getRawAuthority() == null
                    || !(uri.getScheme().equalsIgnoreCase("http") || uri.getScheme().equalsIgnoreCase("https"))))
            || (!uri.isAbsolute() && (!route.startsWith("/") || uri.getRawAuthority() != null))) {
        throw new IllegalArgumentException("Expected a literal HTTP path or URL");
    }
    String path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    List<RequestField> query = question < 0 ? List.of() : fields(target.substring(question + 1));
    String name = identifier(title.isEmpty() ? method.toLowerCase(Locale.ROOT) + " " + path : title);
    if (!names.add(name)) {
        throw new IllegalArgumentException("Duplicate handler name " + name);
    }

    var headers = new ArrayList<RequestField>();
    var headerNames = new HashSet<String>();
    boolean isForm = false;
    while (index < lines.length && !lines[index].isBlank() && !isResponseHandler(lines[index])) {
        String line = lines[index++];
        int colon = line.indexOf(':');
        if (colon <= 0 || !HEADER_NAME.matcher(line.substring(0, colon)).matches()) {
            throw new IllegalArgumentException("Expected an HTTP header");
        }
        String header = line.substring(0, colon);
        String lower = header.toLowerCase(Locale.ROOT);
        if (!headerNames.add(lower)) {
            throw new IllegalArgumentException("Duplicate header " + header);
        }
        String example = line.substring(colon + 1).strip();
        if (lower.equals("content-type")) {
            if (example.contains("{{") || example.isEmpty()) {
                throw new IllegalArgumentException("Content-Type must have a literal media type");
            }
            int semicolon = example.indexOf(';');
            String media = (semicolon < 0 ? example : example.substring(0, semicolon)).stripTrailing();
            isForm = media.equalsIgnoreCase(FORM);
        }
        headers.add(new RequestField(header, template(example, false)));
    }

    var body = new StringJoiner("\n");
    for (; index < lines.length && !isResponseHandler(lines[index]); index++) {
        body.add(lines[index]);
    }
    String bodyExample = body.toString().strip();
    return new Endpoint(name, method, path, headers, query,
            isForm ? fields(bodyExample) : List.of(),
            isForm || bodyExample.isEmpty() ? null : template(bodyExample, false), response);
}

private static List<RequestField> fields(String example) {
    if (example.isEmpty()) {
        return List.of();
    }
    var fields = new ArrayList<RequestField>();
    var names = new HashSet<String>();
    for (String pair : example.split("&", -1)) {
        int equal = pair.indexOf('=');
        if (equal <= 0 || pair.substring(0, equal).contains("{{")) {
            throw new IllegalArgumentException("Expected a literal field name followed by '='");
        }
        String name = URLDecoder.decode(pair.substring(0, equal), StandardCharsets.UTF_8);
        if (!names.add(name)) {
            throw new IllegalArgumentException("Duplicate field " + name);
        }
        fields.add(new RequestField(name, template(pair.substring(equal + 1).strip(), true)));
    }
    return fields;
}

private static Template template(String example, boolean encoded) {
    var matcher = VARIABLE.matcher(example);
    if (!matcher.find()) {
        return new Template(templateLiteral(example, encoded), null, "");
    }
    String prefix = templateLiteral(example.substring(0, matcher.start()), encoded);
    String variable = matcher.group(1);
    String suffix = templateLiteral(example.substring(matcher.end()), encoded);
    return new Template(prefix, variable, suffix);
}

private static String templateLiteral(String value, boolean encoded) {
    if (value.contains("{{")) {
        throw new IllegalArgumentException("Expected at most one {{variable}} per value");
    }
    return encoded ? URLDecoder.decode(value, StandardCharsets.UTF_8) : value;
}

private static boolean isPreamble(String line) {
    return line.isEmpty() || line.startsWith("#") || line.startsWith("//") || line.startsWith("@");
}

private static String uncomment(String line) {
    String value = line.strip();
    if (value.startsWith("#")) return value.substring(1).strip();
    if (value.startsWith("//")) return value.substring(2).strip();
    return value;
}

private static int jsonDepth(String source) {
    var tokens = JSON_TOKEN.matcher(source);
    int depth = 0;
    while (tokens.find()) {
        switch (tokens.group()) {
            case "{", "[" -> depth++;
            case "}", "]" -> depth--;
            default -> { }
        }
    }
    return depth;
}

private static final class JsonResponseParser {
    private final String source;
    private final java.util.regex.Matcher tokens;
    private final List<String> literals = new ArrayList<>();
    private final List<String> variables = new ArrayList<>();
    private final StringBuilder literal = new StringBuilder();
    private int index;
    private String token;

    private JsonResponseParser(String source) {
        this.source = source;
        tokens = JSON_TOKEN.matcher(source);
    }

    private ResponseTemplate parse() {
        next();
        value();
        if (!token.isEmpty()) throw invalid();
        literals.add(literal.toString());
        return new ResponseTemplate(literals, variables);
    }

    private void next() {
        while (index < source.length() && Character.isWhitespace(source.charAt(index))) index++;
        if (index == source.length()) {
            token = "";
            return;
        }
        if (!tokens.region(index, source.length()).lookingAt()) throw invalid();
        token = tokens.group();
        index = tokens.end();
    }

    private void append() {
        literal.append(token);
        next();
    }

    private void expect(String expected) {
        if (!token.equals(expected)) throw invalid();
        append();
    }

    private void value() {
        switch (token) {
            case "{" -> collection("}", true);
            case "[" -> collection("]", false);
            case "", "}", "]", ":", "," -> throw invalid();
            default -> {
                String candidate = token.startsWith("\"") ? token.substring(1, token.length() - 1) : token;
                var variable = VARIABLE.matcher(candidate);
                if (variable.matches()) {
                    literals.add(literal.toString());
                    literal.setLength(0);
                    variables.add(variable.group(1));
                    next();
                } else {
                    append();
                }
            }
        }
    }

    private void collection(String end, boolean object) {
        append();
        if (!token.equals(end)) {
            for (;;) {
                if (object) {
                    if (!token.startsWith("\"")) throw invalid();
                    append();
                    expect(":");
                }
                value();
                if (!token.equals(",")) break;
                append();
            }
        }
        expect(end);
    }

    private IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid JSON @response near character " + index);
    }
}

private static boolean isResponseHandler(String line) {
    String value = line.stripLeading();
    return value.startsWith("> ") || value.startsWith(">{%") || value.startsWith(">>");
}

private static String generate(String className, List<Endpoint> endpoints) {
    var out = new StringBuilder();
    var bytes = new LinkedHashMap<String, String>();
    var paths = new LinkedHashMap<String, List<Endpoint>>();
    for (Endpoint endpoint : endpoints) {
        paths.computeIfAbsent(endpoint.path(), _ -> new ArrayList<>()).add(endpoint);
    }
    out.append("""
            import com.sun.net.httpserver.HttpExchange;
            import com.sun.net.httpserver.HttpServer;
            import java.io.IOException;
            import java.net.InetAddress;
            import java.net.InetSocketAddress;
            import java.nio.ByteBuffer;
            import java.nio.charset.CharacterCodingException;
            import java.util.Arrays;
            import java.util.List;
            import java.util.Objects;
            import java.util.concurrent.Executor;

            import static java.nio.charset.StandardCharsets.UTF_8;

            public final class %s implements AutoCloseable {
                public interface Handler {
            """.formatted(className));
    for (Endpoint endpoint : endpoints) {
        String type = endpoint.response() == null ? "Response" : endpoint.response().handlerType(endpoint);
        line(out, 2, "%s %s(%s request) throws IOException;", type, endpoint.name(), endpoint.requestType());
    }
    out.append("    }\n\n");

    var support = new StringBuilder();
    for (Endpoint endpoint : endpoints) {
        var captures = captures(endpoint);
        var components = new StringJoiner(", ");
        for (Capture capture : captures.values()) {
            components.add("String " + capture.name());
        }
        line(out, 1, "public record %s(%s) {}", endpoint.requestType(), components);
        out.append('\n');
        if (captures.isEmpty()) {
            line(support, 1, "private static final %s EMPTY_%s = new %s();",
                    endpoint.requestType(), endpoint.name(), endpoint.requestType());
            support.append('\n');
        }
        emitParser(support, endpoint, captures, bytes);
        emitResponse(out, support, endpoint, bytes);
    }
    out.append(LIFECYCLE.replace("SERVER_TYPE", className)).append(SERVER);
    out.append("""
                private Response route(HttpExchange exchange) throws IOException {
                    return switch (exchange.getRequestURI().getRawPath()) {
            """);
    for (var path : paths.entrySet()) {
        line(out, 3, "case %s -> switch (exchange.getRequestMethod()) {", literal(path.getKey()));
        var allow = new StringJoiner(", ");
        for (Endpoint endpoint : path.getValue()) {
            allow.add(endpoint.method());
            emitDispatch(out, endpoint);
        }
        line(out, 4, "default -> methodNotAllowed(exchange, %s);", literal(allow.toString()));
        out.append("            };\n");
    }
    out.append("""
                        default -> NOT_FOUND;
                    };
                }

            """).append(support);
    for (var constant : bytes.entrySet()) {
        line(out, 1, "private static final byte[] %s = %s.getBytes(UTF_8);",
                constant.getValue(), literal(constant.getKey()));
    }
    out.append('\n').append(DECODERS);
    if (endpoints.stream().anyMatch(endpoint -> endpoint.response() != null
            && endpoint.response().variables().size() == 1)) {
        out.append('\n').append(ASCII_JSON_WRITER);
    }
    if (endpoints.stream().anyMatch(endpoint -> endpoint.response() != null
            && !endpoint.response().variables().isEmpty())) {
        out.append('\n').append(JSON_WRITER);
    }
    return out.append("}\n").toString();
}

private static void emitResponse(StringBuilder out, StringBuilder support, Endpoint endpoint, Map<String, String> bytes) {
    ResponseTemplate response = endpoint.response();
    if (response == null || response.literals().isEmpty()) return;
    if (response.variables().isEmpty()) {
        line(support, 1, "private static final Response RESPONSE_%s = new Response(200, \"application/json\",",
                endpoint.name());
        line(support, 3, "%s.getBytes(UTF_8));", literal(response.literals().getFirst()));
    } else {
        var components = new LinkedHashMap<String, String>();
        var used = new HashSet<>(OBJECT_METHODS);
        for (String variable : response.variables()) {
            components.computeIfAbsent(variable, name -> uniqueIdentifier(name, used));
        }
        var parameters = new StringJoiner(", ");
        for (String field : components.values()) {
            parameters.add("String " + field);
        }
        line(out, 1, "public record %s(%s) {}", endpoint.responseType(), parameters);
        out.append('\n');
        line(support, 1, "private static Response encode%s(%s response) {",
                endpoint.responseType(), endpoint.responseType());
        if (response.variables().size() == 1) {
            String prefix = byteConstant(bytes, response.literals().getFirst() + "\"");
            String suffix = byteConstant(bytes, "\"" + response.literals().getLast());
            line(support, 2, "String value = response.%s();", components.get(response.variables().getFirst()));
            line(support, 2, "int size = asciiJsonLength(value);");
            line(support, 2, "if (size >= 0) {");
            line(support, 3, "byte[] body = Arrays.copyOf(%s, %s.length + size + %s.length);", prefix, prefix, suffix);
            line(support, 3, "if (size == value.length()) {");
            line(support, 4, "for (int i = 0; i < size; i++) body[%s.length + i] = (byte) value.charAt(i);", prefix);
            line(support, 3, "} else {");
            line(support, 4, "writeQuotedAscii(body, %s.length, value);", prefix);
            line(support, 3, "}");
            line(support, 3, "System.arraycopy(%s, 0, body, %s.length + size, %s.length);", suffix, prefix, suffix);
            line(support, 3, "return new Response(200, \"application/json\", body);");
            line(support, 2, "}");
        }
        int fixedLength = response.literals().stream().mapToInt(String::length).sum();
        line(support, 2, "var json = new StringBuilder(%d);", fixedLength + response.variables().size() * 16);
        for (int index = 0; index < response.literals().size(); index++) {
            String fragment = response.literals().get(index);
            if (!fragment.isEmpty()) {
                line(support, 2, "json.append(%s);", literal(fragment));
            }
            if (index < response.variables().size()) {
                line(support, 2, "appendJsonString(json, response.%s());",
                        components.get(response.variables().get(index)));
            }
        }
        line(support, 2, "return new Response(200, \"application/json\", json.toString().getBytes(UTF_8));");
        support.append("    }\n");
    }
    support.append('\n');
}

private static void emitDispatch(StringBuilder out, Endpoint endpoint) {
    String method = literal(endpoint.method());
    String invoke = "handler." + endpoint.name() + "(parse" + endpoint.requestType() + "(exchange))";
    ResponseTemplate response = endpoint.response();
    if (response == null) {
        line(out, 4, "case %s -> %s;", method, invoke);
    } else if (!response.variables().isEmpty()) {
        line(out, 4, "case %s -> encode%s(%s);", method, endpoint.responseType(), invoke);
    } else {
        line(out, 4, "case %s -> {", method);
        line(out, 5, "%s;", invoke);
        line(out, 5, "yield %s;", response.literals().isEmpty() ? "Response.NO_CONTENT" : "RESPONSE_" + endpoint.name());
        line(out, 4, "}");
    }
}

private static Map<String, Capture> captures(Endpoint endpoint) {
    var counts = new LinkedHashMap<String, Integer>();
    for (List<RequestField> fields : List.of(endpoint.headers(), endpoint.query(), endpoint.form())) {
        for (RequestField field : fields) {
            String variable = field.value().variable();
            if (variable != null) counts.merge(variable, 1, Integer::sum);
        }
    }
    if (endpoint.body() != null && !endpoint.body().fixed()) {
        counts.merge(endpoint.body().variable(), 1, Integer::sum);
    }
    var captures = new LinkedHashMap<String, Capture>();
    var used = new HashSet<>(OBJECT_METHODS);
    for (var entry : counts.entrySet()) {
        String name = uniqueIdentifier(entry.getKey(), used);
        captures.put(entry.getKey(), new Capture(name, captures.size(), entry.getValue() > 1));
    }
    return captures;
}

private static String uniqueIdentifier(String variable, Set<String> used) {
    String base = identifier(variable);
    String name = base;
    for (int suffix = 2; !used.add(name); suffix++) {
        name = base + suffix;
    }
    return name;
}

private static void emitParser(StringBuilder out, Endpoint endpoint, Map<String, Capture> captures,
                               Map<String, String> bytes) {
    line(out, 1, "private static %s parse%s(HttpExchange exchange) throws IOException {",
            endpoint.requestType(), endpoint.requestType());
    for (Capture capture : captures.values()) {
        line(out, 2, "String value%d = null;", capture.index());
    }
    for (RequestField header : endpoint.headers()) {
        String value = "header(exchange, " + literal(header.name()) + ")";
        Template expected = header.value();
        if (header.name().equalsIgnoreCase("Content-Type")) {
            String matches = expected.prefix().contains(";")
                    ? literal(expected.prefix()) + ".equalsIgnoreCase(" + value + ")"
                    : "matchesMediaType(" + value + ", " + literal(expected.prefix()) + ")";
            line(out, 2, "if (!%s) throw UNSUPPORTED_MEDIA_TYPE;", matches);
        } else if (expected.fixed()) {
            line(out, 2, "if (!%s.equals(%s)) throw BAD_REQUEST;", literal(expected.prefix()), value);
        } else {
            String expression = "capture(" + value + ", " + literal(expected.prefix()) + ", "
                    + literal(expected.suffix()) + ")";
            emitCapture(out, 2, captures.get(expected.variable()), expression);
        }
    }
    line(out, 2, "String rawQuery = exchange.getRequestURI().getRawQuery();");
    if (endpoint.query().isEmpty()) {
        line(out, 2, "if (rawQuery != null && !rawQuery.isEmpty()) throw BAD_REQUEST;");
    } else {
        line(out, 2, "if (rawQuery == null) throw BAD_REQUEST;");
        emitFields(out, endpoint.query(), "rawQuery.getBytes(UTF_8)", captures, bytes);
    }
    if (!endpoint.form().isEmpty()) {
        emitFields(out, endpoint.form(), "readBody(exchange)", captures, bytes);
    } else if (endpoint.body() != null) {
        line(out, 2, "byte[] body = readBody(exchange);");
        emitByteValue(out, 2, endpoint.body(), "body", "0", "body.length", captures, bytes);
    } else {
        line(out, 2, "if (exchange.getRequestBody().read() != -1) throw BAD_REQUEST;");
    }

    if (captures.isEmpty()) {
        line(out, 2, "return EMPTY_%s;", endpoint.name());
    } else {
        var args = new StringJoiner(", ");
        for (Capture capture : captures.values()) {
            args.add("value" + capture.index());
        }
        line(out, 2, "return new %s(%s);", endpoint.requestType(), args);
    }
    out.append("    }\n\n");
}

private static void emitFields(StringBuilder out, List<RequestField> fields, String input,
                               Map<String, Capture> captures, Map<String, String> bytes) {
    var byLength = new TreeMap<Integer, List<Integer>>();
    var constants = new ArrayList<String>();
    for (int i = 0; i < fields.size(); i++) {
        String key = fields.get(i).name();
        byLength.computeIfAbsent(key.getBytes(StandardCharsets.UTF_8).length, _ -> new ArrayList<>()).add(i);
        constants.add(byteConstant(bytes, key));
    }
    int groups = (fields.size() + Long.SIZE - 1) / Long.SIZE;
    out.append("        {\n");
    line(out, 3, "byte[] data = %s;", input);
    for (int group = 0; group < groups; group++) {
        line(out, 3, "long seen%d = 0;", group);
    }
    out.append("""
                        if (data.length == 0 || data[data.length - 1] == '&') throw BAD_REQUEST;
                        for (int start = 0; start < data.length; ) {
                            int end = start;
                            int equal = -1;
                            while (end < data.length && data[end] != '&') {
                                if (data[end] == '=' && equal < 0) equal = end;
                                end++;
                            }
                            if (equal <= start) throw BAD_REQUEST;
                            int keyEnd = decodeForm(data, start, equal);
                            int valueStart = equal + 1;
                            int valueEnd = decodeForm(data, valueStart, end);
                            switch (keyEnd - start) {
            """);
    for (var entry : byLength.entrySet()) {
        line(out, 5, "case %d -> {", entry.getKey());
        for (int field : entry.getValue()) {
            line(out, 6, "if (matches(data, start, %s)) {", constants.get(field));
            int group = field / Long.SIZE;
            String bit = longLiteral(1L << (field % Long.SIZE));
            line(out, 7, "if ((seen%d & %s) != 0) throw BAD_REQUEST;", group, bit);
            line(out, 7, "seen%d |= %s;", group, bit);
            emitByteValue(out, 7, fields.get(field).value(), "data", "valueStart", "valueEnd", captures, bytes);
            line(out, 7, "start = end + 1;");
            line(out, 7, "continue;");
            line(out, 6, "}");
        }
        out.append("                        throw BAD_REQUEST;\n                    }\n");
    }
    out.append("""
                                default -> throw BAD_REQUEST;
                            }
                        }
            """);
    for (int group = 0; group < groups; group++) {
        int size = Math.min(Long.SIZE, fields.size() - group * Long.SIZE);
        long full = -1L >>> (Long.SIZE - size);
        line(out, 3, "if (seen%d != %s) throw BAD_REQUEST;", group, longLiteral(full));
    }
    out.append("        }\n");
}

private static void emitByteValue(StringBuilder out, int indent, Template expected,
                                  String data, String start, String end, Map<String, Capture> captures,
                                  Map<String, String> bytes) {
    String prefix = expected.prefix().isEmpty() ? null : byteConstant(bytes, expected.prefix());
    if (expected.fixed()) {
        if (prefix == null) {
            line(out, indent, "if (%s != %s) throw BAD_REQUEST;", start, end);
        } else {
            line(out, indent, "if (%s - %s != %s.length || !matches(%s, %s, %s)) throw BAD_REQUEST;",
                    end, start, prefix, data, start, prefix);
        }
        return;
    }
    String suffix = expected.suffix().isEmpty() ? null : byteConstant(bytes, expected.suffix());
    String expression = prefix == null && suffix == null
            ? "utf8(" + data + ", " + start + ", " + end + ")"
            : "capture(" + data + ", " + start + ", " + end + ", " + prefix + ", " + suffix + ")";
    emitCapture(out, indent, captures.get(expected.variable()), expression);
}

private static void emitCapture(StringBuilder out, int indent, Capture capture, String expression) {
    int index = capture.index();
    if (capture.repeated()) {
        line(out, indent, "value%d = sameValue(value%d, %s);", index, index, expression);
    } else {
        line(out, indent, "value%d = %s;", index, expression);
    }
}

private static String byteConstant(Map<String, String> bytes, String value) {
    return bytes.computeIfAbsent(value, _ -> "BYTES_" + bytes.size());
}

private static String longLiteral(long value) {
    return "0x" + Long.toHexString(value) + "L";
}

private static void line(StringBuilder out, int indent, String format, Object... args) {
    out.append("    ".repeat(indent)).append(format.formatted(args)).append('\n');
}

private static String identifier(String value) {
    var name = new StringBuilder();
    for (String part : value.split("[^a-zA-Z0-9]+")) {
        if (!part.isEmpty()) {
            name.append(name.isEmpty() ? Character.toLowerCase(part.charAt(0))
                    : Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
    }
    if (name.isEmpty()) {
        return "_value";
    }
    if (!Character.isJavaIdentifierStart(name.charAt(0)) || SourceVersion.isKeyword(name)) {
        name.insert(0, '_');
    }
    return name.toString();
}

private static String capitalize(String value) {
    return Character.toUpperCase(value.charAt(0)) + value.substring(1);
}

private static String literal(String value) {
    var out = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
        char ch = value.charAt(i);
        switch (ch) {
            case '"' -> out.append("\\\"");
            case '\\' -> out.append("\\\\");
            case '\t' -> out.append("\\t");
            case '\r' -> out.append("\\r");
            case '\n' -> out.append("\\n");
            default -> {
                if (ch < 32 || ch == 127) {
                    out.append('\\').append(Integer.toOctalString(512 + ch).substring(1));
                } else {
                    out.append(ch);
                }
            }
        }
    }
    return out.append('"').toString();
}

private static final String LIFECYCLE = """
                private final Handler handler;
                private final HttpServer server;

                public SERVER_TYPE(Handler handler) throws IOException {
                    this(new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080), handler);
                }

                public SERVER_TYPE(InetSocketAddress address, Handler handler) throws IOException {
                    this(createHttpServer(address, handler), handler);
                }

                /** Registers the root handler on the supplied server. Closing this wrapper stops that server. */
                public SERVER_TYPE(HttpServer server, Handler handler) {
                    this.handler = Objects.requireNonNull(handler, "handler");
                    this.server = Objects.requireNonNull(server, "server");
                    this.server.createContext("/", this::handle);
                }

                private static HttpServer createHttpServer(InetSocketAddress address, Handler handler) throws IOException {
                    Objects.requireNonNull(handler, "handler");
                    return HttpServer.create(address, 0);
                }

                public InetSocketAddress address() {
                    return server.getAddress();
                }

                public void setExecutor(Executor executor) {
                    server.setExecutor(executor);
                }

                public void start() {
                    server.start();
                }

                @Override
                public void close() {
                    server.stop(0);
                }

            """;

private static final String SERVER = """
                public record Response(int status, String contentType, byte[] body) {
                    public static final Response NO_CONTENT = empty(204);

                    public Response {
                        if (status < 200 || status > 599) {
                            throw new IllegalArgumentException("Expected a final HTTP status");
                        }
                    }

                    public static Response empty(int status) {
                        return new Response(status, null, null);
                    }

                    public static Response text(int status, String text) {
                        return new Response(status, "text/plain; charset=utf-8", text.getBytes(UTF_8));
                    }
                }

                private static final Response NOT_FOUND = Response.empty(404);
                private static final Response METHOD_NOT_ALLOWED = Response.empty(405);
                private static final Response INTERNAL_ERROR = Response.empty(500);
                private static final InvalidRequest BAD_REQUEST = new InvalidRequest(400);
                private static final InvalidRequest TOO_LARGE = new InvalidRequest(413);
                private static final InvalidRequest UNSUPPORTED_MEDIA_TYPE = new InvalidRequest(415);
                private static final int MAX_BODY_BYTES = 1024 * 1024;
                private static final System.Logger LOG = System.getLogger("Generated HTTP server");

                private void handle(HttpExchange exchange) throws IOException {
                    try (exchange) {
                        Response response;
                        try {
                            response = Objects.requireNonNull(route(exchange));
                        } catch (InvalidRequest failure) {
                            response = failure.response;
                        } catch (IOException | RuntimeException failure) {
                            LOG.log(System.Logger.Level.ERROR, "Request failed", failure);
                            response = INTERNAL_ERROR;
                        }
                        byte[] body = response.body();
                        int length = body == null ? 0 : body.length;
                        if (response.contentType() != null) {
                            exchange.getResponseHeaders().set("Content-Type", response.contentType());
                        }
                        if (response.status() == 204 || response.status() == 205 || response.status() == 304) {
                            length = 0;
                        }
                        if ("HEAD".equals(exchange.getRequestMethod()) && length > 0) {
                            exchange.getResponseHeaders().set("Content-Length", Integer.toString(length));
                            length = 0;
                        }
                        exchange.sendResponseHeaders(response.status(), length == 0 ? -1 : length);
                        if (length > 0) exchange.getResponseBody().write(body);
                    }
                }

                private static Response methodNotAllowed(HttpExchange exchange, String allow) {
                    exchange.getResponseHeaders().set("Allow", allow);
                    return METHOD_NOT_ALLOWED;
                }

                private static final class InvalidRequest extends RuntimeException {
                    private static final long serialVersionUID = 1L;
                    private final transient Response response;

                    private InvalidRequest(int status) {
                        super(null, null, false, false);
                        response = Response.empty(status);
                    }
                }

            """;

private static final String ASCII_JSON_WRITER = """
                private static int asciiJsonLength(String value) {
                    if (value == null) return -1;
                    int length = value.length();
                    for (int i = 0; i < value.length(); i++) {
                        char ch = value.charAt(i);
                        if (ch < 0x20 || ch > 0x7f) return -1;
                        if (ch == '"' || ch == '\\\\') length++;
                    }
                    return length;
                }

                private static void writeQuotedAscii(byte[] body, int offset, String value) {
                    for (int i = 0; i < value.length(); i++) {
                        char ch = value.charAt(i);
                        if (ch == '"' || ch == '\\\\') body[offset++] = '\\\\';
                        body[offset++] = (byte) ch;
                    }
                }

            """;

private static final String JSON_WRITER = """
                private static void appendJsonString(StringBuilder json, String value) {
                    if (value == null) {
                        json.append("null");
                        return;
                    }
                    json.append('"');
                    int start = 0;
                    for (int index = 0; index < value.length(); index++) {
                        char ch = value.charAt(index);
                        if (Character.isHighSurrogate(ch) && index + 1 < value.length()
                                && Character.isLowSurrogate(value.charAt(index + 1))) {
                            index++;
                            continue;
                        }
                        if (ch >= 0x20 && ch != '"' && ch != '\\\\' && !Character.isSurrogate(ch)) continue;
                        json.append(value, start, index);
                        switch (ch) {
                            case '"', '\\\\' -> json.append('\\\\').append(ch);
                            case '\\b' -> json.append("\\\\b");
                            case '\\f' -> json.append("\\\\f");
                            case '\\n' -> json.append("\\\\n");
                            case '\\r' -> json.append("\\\\r");
                            case '\\t' -> json.append("\\\\t");
                            default -> {
                                json.append("\\\\u");
                                for (int shift = 12; shift >= 0; shift -= 4) {
                                    json.append(Character.forDigit((ch >>> shift) & 15, 16));
                                }
                            }
                        }
                        start = index + 1;
                    }
                    json.append(value, start, value.length()).append('"');
                }
            """;

private static final String DECODERS = """
                private static String header(HttpExchange exchange, String name) {
                    List<String> values = exchange.getRequestHeaders().get(name);
                    if (values == null) return null;
                    if (values.size() != 1) throw BAD_REQUEST;
                    return values.getFirst();
                }

                private static boolean matchesMediaType(String actual, String expected) {
                    if (actual == null) return false;
                    int end = actual.indexOf(';');
                    if (end < 0) return expected.equalsIgnoreCase(actual);
                    while (end > 0 && (actual.charAt(end - 1) == ' ' || actual.charAt(end - 1) == '\\t')) end--;
                    return end == expected.length() && actual.regionMatches(true, 0, expected, 0, end);
                }

                private static String capture(String value, String prefix, String suffix) {
                    if (value == null || value.length() < prefix.length() + suffix.length()
                            || !value.startsWith(prefix) || !value.endsWith(suffix)) throw BAD_REQUEST;
                    return value.substring(prefix.length(), value.length() - suffix.length());
                }

                private static String sameValue(String previous, String value) {
                    if (previous != null && !previous.equals(value)) throw BAD_REQUEST;
                    return value;
                }

                private static byte[] readBody(HttpExchange exchange) throws IOException {
                    var input = exchange.getRequestBody();
                    String contentLength = header(exchange, "Content-Length");
                    if (contentLength != null) {
                        long length;
                        try {
                            length = Long.parseLong(contentLength);
                        } catch (NumberFormatException e) {
                            throw BAD_REQUEST;
                        }
                        if (length < 0) throw BAD_REQUEST;
                        if (length > MAX_BODY_BYTES) throw TOO_LARGE;
                        byte[] body = new byte[(int) length];
                        if (input.readNBytes(body, 0, body.length) != body.length) throw BAD_REQUEST;
                        return body;
                    }
                    byte[] body = input.readNBytes(MAX_BODY_BYTES + 1);
                    if (body.length > MAX_BODY_BYTES) throw TOO_LARGE;
                    return body;
                }

                private static boolean matches(byte[] data, int start, byte[] expected) {
                    return Arrays.equals(data, start, start + expected.length, expected, 0, expected.length);
                }

                private static String capture(byte[] data, int start, int end, byte[] prefix, byte[] suffix) {
                    int first = start + (prefix == null ? 0 : prefix.length);
                    int last = end - (suffix == null ? 0 : suffix.length);
                    if (first > last || (prefix != null && !matches(data, start, prefix))
                            || (suffix != null && !matches(data, last, suffix))) throw BAD_REQUEST;
                    return utf8(data, first, last);
                }

                private static int decodeForm(byte[] data, int start, int end) {
                    int read = start;
                    while (read < end && data[read] != '+' && data[read] != '%') read++;
                    int write = read;
                    while (read < end) {
                        byte value = data[read++];
                        if (value == '+') {
                            value = ' ';
                        } else if (value == '%') {
                            if (end - read < 2) throw BAD_REQUEST;
                            int high = hex(data[read++]);
                            int low = hex(data[read++]);
                            if ((high | low) < 0) throw BAD_REQUEST;
                            value = (byte) ((high << 4) | low);
                        }
                        data[write++] = value;
                    }
                    return write;
                }

                private static int hex(byte value) {
                    if (value >= '0' && value <= '9') return value - '0';
                    int lower = value | 0x20;
                    return lower >= 'a' && lower <= 'f' ? lower - 'a' + 10 : -1;
                }

                private static String utf8(byte[] data, int start, int end) {
                    if (start == end) return "";
                    for (int i = start; i < end; i++) {
                        if (data[i] < 0) {
                            try {
                                return UTF_8.newDecoder().decode(ByteBuffer.wrap(data, start, end - start)).toString();
                            } catch (CharacterCodingException e) {
                                throw BAD_REQUEST;
                            }
                        }
                    }
                    return new String(data, start, end - start, UTF_8);
                }
            """;
