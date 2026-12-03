import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.regex.Pattern;
import javax.lang.model.SourceVersion;

private static final Pattern REQUEST = Pattern.compile("([A-Z]+)\\s+(.+?)(?:\\s+HTTP/\\S+)?");
private static final Pattern VARIABLE = Pattern.compile("\\{\\{\\s*([\\w.-]+)\\s*}}");
private static final Pattern DECLARED_VARIABLE = Pattern.compile("@([\\w.-]+)\\s*=\\s*(.*)");
private static final Pattern RESPONSE_TAG = Pattern.compile("@response(?:\\s+(.*))?");
private static final Pattern JSON_TOKEN = Pattern.compile(VARIABLE.pattern()
        + "|\"(?:[^\"\\\\\\x00-\\x1f]|\\\\(?:[\"\\\\/bfnrt]|u[0-9a-fA-F]{4}))*\""
        + "|[{}\\[\\]:,]|true|false|null|-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?");
private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
private static final String FORM = "application/x-www-form-urlencoded";
private static final String JSON_MEDIA = "application/json";
private static final Set<String> OBJECT_METHODS = Set.of(
        "clone", "finalize", "getClass", "hashCode", "notify", "notifyAll", "toString", "wait");
private static final Set<String> RESERVED_TYPES = Set.of(
        "Handler", "Response", "Provider", "InvalidRequest", "RequestCtx", "Scratch",
        "FastHttpServer", "FastHttpsServer", "FastContext", "FastExchange", "DateSnapshot",
        "HttpExchange", "HttpServer", "HttpsServer", "HttpsConfigurator", "HttpsParameters",
        "HttpContext", "HttpHandler", "Headers", "Filter", "Authenticator", "HttpPrincipal",
        "HttpServerProvider", "IOException", "InputStream", "OutputStream", "InetAddress",
        "InetSocketAddress", "ServerSocket", "Socket", "URI", "ByteBuffer", "ByteOrder",
        "StandardCharsets", "MethodHandles", "VarHandle", "DateTimeFormatter", "Instant",
        "ZoneOffset", "ZonedDateTime", "ArrayList", "Arrays", "Collections", "HashMap",
        "List", "Locale", "Map", "Objects", "Set", "ConcurrentHashMap", "Executor",
        "AtomicBoolean", "AtomicInteger", "SSLContext", "SSLServerSocket", "SSLSocket",
        "Object", "String", "Long", "Integer", "Short", "Byte", "Boolean", "Character",
        "Math", "System", "Thread", "Throwable", "Exception", "RuntimeException",
        "IllegalArgumentException", "IllegalStateException", "NumberFormatException",
        "UnsupportedOperationException", "AutoCloseable", "Override", "SuppressWarnings");

private record Template(String prefix, String variable, String suffix) {
    boolean fixed() {
        return variable == null;
    }
}

private record RequestField(String name, Template value) {
}

private record JsonFieldSpec(String key, Template value, boolean stringValue) {
}

private record Capture(String name, int index, boolean repeated) {
}

private record ResponseTemplate(List<String> literals, List<String> variables, List<Boolean> inStringQuotes) {
    String handlerType(String responseType) {
        return variables.isEmpty() ? "void" : responseType;
    }
}

private record PathSegment(String literal, Template capture) {
}

private record Endpoint(int section, String name, String requestType, String responseType,
                        String method, String path, List<PathSegment> dynamicPath,
                        List<RequestField> headers, List<RequestField> query,
                        List<RequestField> form, List<JsonFieldSpec> jsonFields,
                        Template body, ResponseTemplate response) {
    boolean isDynamicPath() {
        return dynamicPath != null;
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
    var usedTypes = new HashSet<>(RESERVED_TYPES);
    className = uniqueTypeName(className, usedTypes);
    Path output = Path.of(args.length == 2 ? args[1] : ".").resolve(className + ".java");
    List<Endpoint> endpoints = parse(Files.readString(source), usedTypes);
    emitWarnings(endpoints);
    Files.writeString(output, generate(className, endpoints));
    IO.println(output);
}

private static void emitWarnings(List<Endpoint> endpoints) {
    for (Endpoint endpoint : endpoints) {
        String label = "Section " + endpoint.section() + " (" + endpoint.method() + " " + endpoint.path() + ")";
        if (endpoint.response() == null) {
            System.err.println("Warning: " + label
                    + ": missing @response; add '# @response' (for 204) or '# @response {...}' "
                    + "to precompile response headers/JSON and avoid dynamic Response allocation.");
        }
        boolean hasContentType = endpoint.headers().stream()
                .anyMatch(h -> h.name().equalsIgnoreCase("Content-Type"));
        if (!hasContentType && (endpoint.body() != null || !endpoint.form().isEmpty() || !endpoint.jsonFields().isEmpty())) {
            System.err.println("Warning: " + label
                    + ": request body has no Content-Type header; specifying Content-Type enables "
                    + "early 415 header rejection before reading the body and structured byte parsing.");
        }
        for (RequestField header : endpoint.headers()) {
            if (header.value().fixed() && (header.name().equalsIgnoreCase("Content-Length")
                    || header.name().equalsIgnoreCase("Transfer-Encoding"))) {
                System.err.println("Warning: " + label + ": literal " + header.name()
                        + " header in .http enforces a fixed framing header check on every request.");
            }
        }
    }
}

private static List<Endpoint> parse(String source, Set<String> usedTypes) {
    var endpoints = new ArrayList<Endpoint>();
    var names = new HashSet<String>(OBJECT_METHODS);
    var routes = new HashSet<List<String>>();
    var fileVariables = new LinkedHashMap<String, String>();
    String[] sections = source.replaceFirst("^\\uFEFF", "").split("(?m)^###", -1);
    for (int section = 0; section < sections.length; section++) {
        String[] lines = sections[section].split("\\R", -1);
        String title = section == 0 ? "" : lines[0].strip();
        int index = section == 0 ? 0 : 1;
        try {
            ResponseTemplate response = null;
            while (index < lines.length) {
                String trimmed = lines[index].strip();
                if (trimmed.startsWith("={%") || trimmed.startsWith("< {%") || trimmed.startsWith("<{%")) {
                    while (!lines[index].contains("%}")) {
                        if (++index == lines.length) {
                            throw new IllegalArgumentException("Unclosed HTTP script block");
                        }
                    }
                    index++;
                    continue;
                }
                var decl = DECLARED_VARIABLE.matcher(trimmed);
                if (decl.matches()) {
                    String rawVal = decl.group(2).strip();
                    int semi = rawVal.indexOf(';');
                    if (semi >= 0) rawVal = rawVal.substring(0, semi).strip();
                    fileVariables.put(decl.group(1), rawVal);
                    int open = lines[index].indexOf("{%");
                    if (open >= 0 && lines[index].indexOf("%}", open + 2) < 0) {
                        while (!lines[index].contains("%}")) {
                            if (++index == lines.length) {
                                throw new IllegalArgumentException("Unclosed HTTP script block");
                            }
                        }
                    }
                    index++;
                    continue;
                }
                if (!isPreamble(trimmed)) break;
                var tag = RESPONSE_TAG.matcher(uncomment(lines[index++]));
                if (!tag.matches()) continue;
                if (response != null) throw new IllegalArgumentException("Duplicate @response");
                String json = tag.group(1);
                if (json == null || json.isBlank()) {
                    response = new ResponseTemplate(List.of(), List.of(), List.of());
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
            Endpoint endpoint = parseEndpoint(section + 1, title, lines, index, names, usedTypes, fileVariables, response);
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

private static Endpoint parseEndpoint(int sectionNumber, String title, String[] lines, int index,
                                      Set<String> names, Set<String> usedTypes,
                                      Map<String, String> fileVariables, ResponseTemplate response) {
    var request = REQUEST.matcher(lines[index++].strip());
    if (!request.matches()) {
        throw new IllegalArgumentException("Expected an HTTP request");
    }
    String method = request.group(1);
    String target = request.group(2);
    if (target.indexOf('#') >= 0) {
        throw new IllegalArgumentException("Expected a literal HTTP path or URL");
    }
    int question = target.indexOf('?');
    String route = question < 0 ? target : target.substring(0, question);
    route = expandLeadingBaseVariable(route, fileVariables);

    String path;
    List<PathSegment> dynamicPath = null;
    if (VARIABLE.matcher(route).find()) {
        String rawPath = extractPathFromTemplateRoute(route);
        path = VARIABLE.matcher(rawPath).replaceAll("{}");
        dynamicPath = parseDynamicPath(rawPath);
    } else {
        URI uri;
        try {
            uri = URI.create(route);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Expected a literal HTTP path or URL", e);
        }
        if (uri.isOpaque()
                || (uri.isAbsolute() && (uri.getRawAuthority() == null
                        || !(uri.getScheme().equalsIgnoreCase("http") || uri.getScheme().equalsIgnoreCase("https"))))
                || (!uri.isAbsolute() && (!route.startsWith("/") || uri.getRawAuthority() != null))) {
            throw new IllegalArgumentException("Expected a literal HTTP path or URL");
        }
        path = uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    }

    List<RequestField> query = question < 0 ? List.of() : fields(target.substring(question + 1));
    String rawBase = identifier(title.isEmpty() ? method.toLowerCase(Locale.ROOT) + " " + path : title);
    String typeStem = capitalize(rawBase.startsWith("_") && rawBase.length() > 1
            && Character.isLetter(rawBase.charAt(1)) ? rawBase.substring(1) : rawBase);
    String baseName = OBJECT_METHODS.contains(rawBase) ? "_" + rawBase : rawBase;
    if (!names.add(baseName)) {
        throw new IllegalArgumentException("Duplicate handler name " + baseName);
    }
    String reqType = uniqueTypeName(typeStem + "Request", usedTypes);
    String respType = response != null && !response.variables().isEmpty()
            ? uniqueTypeName(typeStem + "Response", usedTypes)
            : typeStem + "Response";

    var headers = new ArrayList<RequestField>();
    var headerNames = new HashSet<String>();
    boolean isForm = false;
    boolean isJson = false;
    while (index < lines.length && !lines[index].isBlank() && !isResponseHandler(lines[index])) {
        String rawLine = lines[index++];
        String stripped = rawLine.strip();
        if (stripped.startsWith("#") || stripped.startsWith("//")) continue;
        int colon = rawLine.indexOf(':');
        if (colon <= 0 || !HEADER_NAME.matcher(rawLine.substring(0, colon).strip()).matches()) {
            throw new IllegalArgumentException("Expected an HTTP header");
        }
        String header = rawLine.substring(0, colon).strip();
        String lower = header.toLowerCase(Locale.ROOT);
        if (!headerNames.add(lower)) {
            throw new IllegalArgumentException("Duplicate header " + header);
        }
        String example = rawLine.substring(colon + 1).strip();
        if (lower.equals("content-type")) {
            if (example.contains("{{") || example.isEmpty()) {
                throw new IllegalArgumentException("Content-Type must have a literal media type");
            }
            int semicolon = example.indexOf(';');
            String media = (semicolon < 0 ? example : example.substring(0, semicolon)).stripTrailing();
            isForm = media.equalsIgnoreCase(FORM);
            isJson = media.equalsIgnoreCase(JSON_MEDIA);
        }
        headers.add(new RequestField(header, template(example, false)));
    }

    var body = new StringJoiner("\n");
    for (; index < lines.length && !isResponseHandler(lines[index]); index++) {
        body.add(lines[index]);
    }
    String bodyExample = body.toString().strip();
    if (isForm && !bodyExample.isEmpty()) {
        bodyExample = bodyExample.replaceAll("&\\s*\\R\\s*|\\s*\\R\\s*&", "&").replaceAll("\\R", "");
    }
    List<RequestField> formFields = isForm ? fields(bodyExample) : List.of();
    List<JsonFieldSpec> jsonFields = List.of();
    Template rawBody = null;
    if (!isForm && !bodyExample.isEmpty()) {
        if (isJson) {
            var parsedJson = tryParseFlatJsonRequest(bodyExample);
            if (parsedJson != null) {
                jsonFields = parsedJson;
            } else {
                rawBody = template(bodyExample, false);
            }
        } else {
            rawBody = template(bodyExample, false);
        }
    }
    return new Endpoint(sectionNumber, baseName, reqType, respType, method, path, dynamicPath,
            headers, query, formFields, jsonFields, rawBody, response);
}

private static String expandLeadingBaseVariable(String route, Map<String, String> fileVariables) {
    var m = VARIABLE.matcher(route);
    if (m.lookingAt()) {
        String val = fileVariables.get(m.group(1));
        if (val != null && (val.startsWith("http://") || val.startsWith("https://") || val.startsWith("/"))) {
            String suffix = route.substring(m.end());
            if (val.endsWith("/") && suffix.startsWith("/")) {
                return val.substring(0, val.length() - 1) + suffix;
            }
            return val + (suffix.isEmpty() ? "/" : suffix);
        }
    }
    return route;
}

private static String extractPathFromTemplateRoute(String route) {
    String probe = VARIABLE.matcher(route).replaceAll("x");
    URI uri;
    try {
        uri = URI.create(probe);
    } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("Expected a literal HTTP path or URL", e);
    }
    if (uri.isOpaque()
            || (uri.isAbsolute() && (uri.getRawAuthority() == null
                    || !(uri.getScheme().equalsIgnoreCase("http") || uri.getScheme().equalsIgnoreCase("https"))))
            || (!uri.isAbsolute() && (!route.startsWith("/") || uri.getRawAuthority() != null))) {
        throw new IllegalArgumentException("Expected a literal HTTP path or URL");
    }
    if (!uri.isAbsolute()) return route;
    int schemeEnd = route.indexOf("://");
    int slash = route.indexOf('/', schemeEnd + 3);
    if (slash < 0) return "/";
    if (VARIABLE.matcher(route.substring(0, slash)).find()) {
        throw new IllegalArgumentException("Expected a literal HTTP authority");
    }
    return route.substring(slash);
}

private static List<PathSegment> parseDynamicPath(String rawPath) {
    String trimmed = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
    String[] parts = trimmed.split("/", -1);
    var segments = new ArrayList<PathSegment>(parts.length);
    for (String part : parts) {
        if (!part.contains("{{")) {
            segments.add(new PathSegment(URLDecoder.decode(part, StandardCharsets.UTF_8), null));
        } else {
            segments.add(new PathSegment(null, template(part, true)));
        }
    }
    return segments;
}

private static List<JsonFieldSpec> tryParseFlatJsonRequest(String source) {
    var matcher = JSON_TOKEN.matcher(source);
    int idx = 0;
    while (idx < source.length() && Character.isWhitespace(source.charAt(idx))) idx++;
    if (idx >= source.length() || source.charAt(idx) != '{') return null;
    idx++;
    var result = new ArrayList<JsonFieldSpec>();
    var seenKeys = new HashSet<String>();
    while (true) {
        while (idx < source.length() && Character.isWhitespace(source.charAt(idx))) idx++;
        if (idx >= source.length()) return null;
        if (source.charAt(idx) == '}') {
            idx++;
            break;
        }
        if (!result.isEmpty()) {
            if (source.charAt(idx) != ',') return null;
            idx++;
            while (idx < source.length() && Character.isWhitespace(source.charAt(idx))) idx++;
        }
        if (!matcher.region(idx, source.length()).lookingAt()) return null;
        String keyTok = matcher.group();
        idx = matcher.end();
        if (!keyTok.startsWith("\"") || keyTok.contains("{{")) return null;
        String key = unescapeJsonLiteral(keyTok.substring(1, keyTok.length() - 1));
        if (!seenKeys.add(key)) return null;
        while (idx < source.length() && Character.isWhitespace(source.charAt(idx))) idx++;
        if (idx >= source.length() || source.charAt(idx) != ':') return null;
        idx++;
        while (idx < source.length() && Character.isWhitespace(source.charAt(idx))) idx++;
        if (!matcher.region(idx, source.length()).lookingAt()) return null;
        String valTok = matcher.group();
        idx = matcher.end();
        if (valTok.equals("{") || valTok.equals("[")) return null;
        if (valTok.startsWith("\"")) {
            String inner = valTok.substring(1, valTok.length() - 1);
            var vm = VARIABLE.matcher(inner);
            if (!vm.find()) {
                result.add(new JsonFieldSpec(key, new Template(unescapeJsonLiteral(inner), null, ""), true));
            } else {
                String pre = inner.substring(0, vm.start());
                String varName = vm.group(1);
                String suf = inner.substring(vm.end());
                if (suf.contains("{{")) return null;
                result.add(new JsonFieldSpec(key,
                        new Template(unescapeJsonLiteral(pre), varName, unescapeJsonLiteral(suf)), true));
            }
        } else {
            var vm = VARIABLE.matcher(valTok);
            if (vm.matches()) {
                result.add(new JsonFieldSpec(key, new Template("", vm.group(1), ""), true));
            } else if (!valTok.contains("{{")) {
                result.add(new JsonFieldSpec(key, new Template(valTok, null, ""), false));
            } else {
                return null;
            }
        }
    }
    while (idx < source.length() && Character.isWhitespace(source.charAt(idx))) idx++;
    return idx == source.length() ? result : null;
}

private static String unescapeJsonLiteral(String raw) {
    if (raw.indexOf('\\') < 0) return raw;
    var sb = new StringBuilder(raw.length());
    for (int i = 0; i < raw.length(); i++) {
        char c = raw.charAt(i);
        if (c != '\\') {
            sb.append(c);
            continue;
        }
        char esc = raw.charAt(++i);
        switch (esc) {
            case '"', '\\', '/' -> sb.append(esc);
            case 'b' -> sb.append('\b');
            case 'f' -> sb.append('\f');
            case 'n' -> sb.append('\n');
            case 'r' -> sb.append('\r');
            case 't' -> sb.append('\t');
            case 'u' -> {
                sb.append((char) Integer.parseInt(raw.substring(i + 1, i + 5), 16));
                i += 4;
            }
            default -> throw new IllegalArgumentException("Invalid JSON escape");
        }
    }
    return sb.toString();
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
    private final List<Boolean> inStringQuotes = new ArrayList<>();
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
        return new ResponseTemplate(literals, variables, inStringQuotes);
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
                boolean quoted = token.startsWith("\"");
                String candidate = quoted ? token.substring(1, token.length() - 1) : token;
                var variable = VARIABLE.matcher(candidate);
                if (variable.matches()) {
                    literals.add(literal.toString());
                    literal.setLength(0);
                    variables.add(variable.group(1));
                    inStringQuotes.add(Boolean.FALSE);
                    next();
                } else if (quoted && variable.find()) {
                    literal.append('"');
                    int pos = 0;
                    variable.reset();
                    while (variable.find()) {
                        literal.append(candidate, pos, variable.start());
                        literals.add(literal.toString());
                        literal.setLength(0);
                        variables.add(variable.group(1));
                        inStringQuotes.add(Boolean.TRUE);
                        pos = variable.end();
                    }
                    literal.append(candidate, pos, candidate.length()).append('"');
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

private static String normalizeHeaderName(String name) {
    if (name.isEmpty()) return name;
    char[] chars = name.toCharArray();
    if (chars[0] >= 'a' && chars[0] <= 'z') {
        chars[0] = (char) (chars[0] - 32);
    }
    for (int i = 1; i < chars.length; i++) {
        if (chars[i] >= 'A' && chars[i] <= 'Z') {
            chars[i] = (char) (chars[i] + 32);
        }
    }
    return new String(chars);
}

private static boolean isSimpleFormKey(String key) {
    if (key.isEmpty()) return false;
    for (int i = 0; i < key.length(); i++) {
        char c = key.charAt(i);
        boolean safe = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
        if (!safe) return false;
    }
    return true;
}

private static boolean isSimpleFormLiteral(String val) {
    for (int i = 0; i < val.length(); i++) {
        char c = val.charAt(i);
        boolean safe = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
        if (!safe) return false;
    }
    return true;
}

private static String generate(String className, List<Endpoint> endpoints) {
    var out = new StringBuilder(32768);
    var bytes = new LinkedHashMap<String, String>();
    var allowLists = new LinkedHashMap<String, String>();
    var staticPaths = new LinkedHashMap<String, List<Endpoint>>();
    var dynamicEndpoints = new ArrayList<Endpoint>();
    for (Endpoint endpoint : endpoints) {
        if (endpoint.isDynamicPath()) {
            dynamicEndpoints.add(endpoint);
        } else {
            staticPaths.computeIfAbsent(endpoint.path(), _ -> new ArrayList<>()).add(endpoint);
        }
    }

    out.append("""
            import com.sun.net.httpserver.Authenticator;
            import com.sun.net.httpserver.Filter;
            import com.sun.net.httpserver.Headers;
            import com.sun.net.httpserver.HttpContext;
            import com.sun.net.httpserver.HttpExchange;
            import com.sun.net.httpserver.HttpHandler;
            import com.sun.net.httpserver.HttpPrincipal;
            import com.sun.net.httpserver.HttpServer;
            import com.sun.net.httpserver.HttpsConfigurator;
            import com.sun.net.httpserver.HttpsParameters;
            import com.sun.net.httpserver.HttpsServer;
            import com.sun.net.httpserver.spi.HttpServerProvider;
            import java.io.ByteArrayInputStream;
            import java.io.ByteArrayOutputStream;
            import java.io.IOException;
            import java.io.InputStream;
            import java.io.OutputStream;
            import java.lang.invoke.MethodHandles;
            import java.lang.invoke.VarHandle;
            import java.net.InetAddress;
            import java.net.InetSocketAddress;
            import java.net.ServerSocket;
            import java.net.Socket;
            import java.net.URI;
            import java.nio.ByteOrder;
            import java.time.Instant;
            import java.time.ZoneOffset;
            import java.time.ZonedDateTime;
            import java.time.format.DateTimeFormatter;
            import java.util.ArrayList;
            import java.util.Arrays;
            import java.util.Collections;
            import java.util.List;
            import java.util.Locale;
            import java.util.Map;
            import java.util.Objects;
            import java.util.Set;
            import java.util.concurrent.ConcurrentHashMap;
            import java.util.concurrent.Executor;
            import java.util.concurrent.atomic.AtomicBoolean;
            import java.util.concurrent.atomic.AtomicInteger;
            import javax.net.ssl.SSLContext;
            import javax.net.ssl.SSLParameters;
            import javax.net.ssl.SSLSocket;

            import static java.nio.charset.StandardCharsets.ISO_8859_1;
            import static java.nio.charset.StandardCharsets.US_ASCII;
            import static java.nio.charset.StandardCharsets.UTF_8;

            public final class %s implements AutoCloseable {
                static {
                    if (System.getProperty("sun.net.httpserver.nodelay") == null) {
                        System.setProperty("sun.net.httpserver.nodelay", "true");
                    }
                    if (System.getProperty("jdk.httpserver.attributes") == null) {
                        System.setProperty("jdk.httpserver.attributes", "context");
                    }
                    if (System.getProperty("com.sun.net.httpserver.HttpServerProvider") == null) {
                        try {
                            String cn = Provider.class.getName();
                            if (Class.forName(cn, false, ClassLoader.getSystemClassLoader()) == Provider.class) {
                                System.setProperty("com.sun.net.httpserver.HttpServerProvider", cn);
                            }
                        } catch (ClassNotFoundException | SecurityException ignored) {
                        }
                    }
                }

                public interface Handler {
            """.formatted(className));

    for (Endpoint endpoint : endpoints) {
        String type = endpoint.response() == null ? "Response" : endpoint.response().handlerType(endpoint.responseType());
        line(out, 2, "%s %s(%s request) throws IOException;", type, endpoint.name(), endpoint.requestType());
    }
    out.append("    }\n\n");

    var support = new StringBuilder(16384);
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
        emitEndpointRunner(support, endpoint, captures);
        emitParser(support, endpoint, captures, bytes);
        emitResponse(out, support, endpoint, bytes);
    }

    out.append(LIFECYCLE.replace("SERVER_TYPE", className)).append(SERVER_CORE);

    // Direct dispatch on RequestCtx (used by BOTH FastHttpServer and HttpExchange!)
    emitRouting(out, staticPaths, dynamicEndpoints, bytes, allowLists);

    out.append(support);
    for (var constant : bytes.entrySet()) {
        line(out, 1, "private static final byte[] %s = %s.getBytes(UTF_8);",
                constant.getValue(), literal(constant.getKey()));
    }
    for (var allow : allowLists.entrySet()) {
        line(out, 1, "private static final List<String> %s = List.of(%s);",
                allow.getValue(), literal(allow.getKey()));
        line(out, 1, "private static final byte[] %s_BYTES = %s.getBytes(US_ASCII);",
                allow.getValue(), literal("Allow: " + allow.getKey() + "\r\nContent-Length: 0\r\n\r\n"));
    }
    out.append('\n')
            .append(RUNTIME_CTX)
            .append(RUNTIME_CONN.replace("SERVER_TYPE", className))
            .append(RUNTIME_SERVER.replace("SERVER_TYPE", className));
    return out.append("}\n").toString();
}

private static void emitRouting(StringBuilder out, Map<String, List<Endpoint>> staticPaths,
                                List<Endpoint> dynamicEndpoints, Map<String, String> bytes,
                                Map<String, String> allowLists) {
    // Group static paths by UTF-8 byte length for zero-allocation byte-slice routing!
    var byLen = new TreeMap<Integer, List<Map.Entry<String, List<Endpoint>>>>();
    for (var entry : staticPaths.entrySet()) {
        int byteLen = entry.getKey().getBytes(StandardCharsets.UTF_8).length;
        byLen.computeIfAbsent(byteLen, _ -> new ArrayList<>()).add(entry);
    }

    out.append("""
                private void dispatch(RequestCtx ctx) throws IOException {
                    byte[] buf = ctx.buf;
                    int ps = ctx.pathStart;
                    int pe = ctx.pathEnd;
                    switch (pe - ps) {
            """);
    for (var lenEntry : byLen.entrySet()) {
        line(out, 3, "case %d -> {", lenEntry.getKey());
        for (var routeEntry : lenEntry.getValue()) {
            String path = routeEntry.getKey();
            byte[] pathBytes = path.getBytes(StandardCharsets.UTF_8);
            line(out, 4, "if (%s) {", inlineByteMatch("buf", "ps", pathBytes, bytes));
            emitMethodSwitch(out, 5, routeEntry.getValue(), bytes, allowLists, false);
            line(out, 5, "return;");
            line(out, 4, "}");
        }
        out.append("            }\n");
    }
    out.append("""
                        default -> { }
                    }
            """);
    if (!dynamicEndpoints.isEmpty()) {
        line(out, 2, "if (dispatchDynamic(ctx)) return;");
    }
    out.append("""
                    ctx.sendStatusEmpty(404);
                }

            """);

    if (!dynamicEndpoints.isEmpty()) {
        var dynamicPaths = new LinkedHashMap<String, List<Endpoint>>();
        for (Endpoint ep : dynamicEndpoints) {
            dynamicPaths.computeIfAbsent(ep.path(), _ -> new ArrayList<>()).add(ep);
        }
        out.append("    private boolean dispatchDynamic(RequestCtx ctx) throws IOException {\n");
        for (var entry : dynamicPaths.entrySet()) {
            List<PathSegment> segs = entry.getValue().getFirst().dynamicPath();
            line(out, 2, "if (ctx.matchPathSegments(%d)) {", segs.size());
            boolean hasFixedCheck = false;
            var cond = new StringBuilder();
            for (int i = 0; i < segs.size(); i++) {
                PathSegment seg = segs.get(i);
                if (seg.literal() != null) {
                    if (hasFixedCheck) cond.append(" && ");
                    cond.append("ctx.pathSegEquals(").append(i).append(", ")
                            .append(byteConstant(bytes, seg.literal())).append(")");
                    hasFixedCheck = true;
                }
            }
            int inner = 3;
            if (hasFixedCheck) {
                line(out, 3, "if (%s) {", cond);
                inner = 4;
            }
            emitMethodSwitch(out, inner, entry.getValue(), bytes, allowLists, true);
            line(out, inner, "return true;");
            if (hasFixedCheck) {
                out.append("            }\n");
            }
            out.append("        }\n");
        }
        out.append("        return false;\n    }\n\n");
    }
}

private static void emitMethodSwitch(StringBuilder out, int indent, List<Endpoint> endpoints,
                                     Map<String, String> bytes, Map<String, String> allowLists,
                                     boolean dynamic) {
    var allowJoiner = new StringJoiner(", ");
    for (Endpoint ep : endpoints) {
        allowJoiner.add(ep.method());
    }
    String allowStr = allowJoiner.toString();
    String allowConst = allowLists.computeIfAbsent(allowStr, _ -> "ALLOW_" + allowLists.size());
    for (Endpoint ep : endpoints) {
        byte[] methodBytes = ep.method().getBytes(StandardCharsets.US_ASCII);
        line(out, indent, "if (ctx.methodEnd - ctx.methodStart == %d && %s) {",
                methodBytes.length, inlineByteMatch("ctx.buf", "ctx.methodStart", methodBytes, bytes));
        emitEndpointInvoke(out, indent + 1, ep);
        line(out, indent + 1, "return%s;", dynamic ? " true" : "");
        line(out, indent, "}");
    }
    line(out, indent, "ctx.sendMethodNotAllowed(%s, %s_BYTES);", allowConst, allowConst);
}

private static void emitEndpointInvoke(StringBuilder out, int indent, Endpoint endpoint) {
    line(out, indent, "invoke_%s(ctx);", endpoint.name());
}

private static void emitEndpointRunner(StringBuilder out, Endpoint endpoint, Map<String, Capture> captures) {
    line(out, 1, "private void invoke_%s(RequestCtx ctx) throws IOException {", endpoint.name());
    String reqExpr;
    if (captures.isEmpty()) {
        line(out, 2, "parse%s(ctx);", endpoint.requestType());
        reqExpr = "EMPTY_" + endpoint.name();
    } else {
        line(out, 2, "String[] v = parse%s(ctx);", endpoint.requestType());
        var args = new StringJoiner(", ");
        for (Capture c : captures.values()) {
            args.add("v[" + c.index() + "]");
        }
        reqExpr = "new " + endpoint.requestType() + "(" + args + ")";
    }
    String invoke = "handler." + endpoint.name() + "(" + reqExpr + ")";
    ResponseTemplate response = endpoint.response();
    if (response == null) {
        line(out, 2, "ctx.sendCustomResponse(Objects.requireNonNull(%s));", invoke);
    } else if (!response.variables().isEmpty()) {
        line(out, 2, "encode%s(ctx, Objects.requireNonNull(%s));", endpoint.responseType(), invoke);
    } else if (response.literals().isEmpty()) {
        line(out, 2, "%s;", invoke);
        line(out, 2, "ctx.send204();");
    } else {
        line(out, 2, "%s;", invoke);
        line(out, 2, "ctx.sendJsonBytes(RESPONSE_BYTES_%s, 0, RESPONSE_BYTES_%s.length);",
                endpoint.name(), endpoint.name());
    }
    out.append("    }\n\n");
}

private static void emitResponse(StringBuilder out, StringBuilder support, Endpoint endpoint, Map<String, String> bytes) {
    ResponseTemplate response = endpoint.response();
    if (response == null || response.literals().isEmpty()) return;
    if (response.variables().isEmpty()) {
        line(support, 1, "private static final byte[] RESPONSE_BYTES_%s = %s.getBytes(UTF_8);",
                endpoint.name(), literal(response.literals().getFirst()));
        support.append('\n');
        return;
    }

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

    line(support, 1, "private static void encode%s(RequestCtx ctx, %s response) throws IOException {",
            endpoint.responseType(), endpoint.responseType());
    if (response.variables().size() == 1 && !response.inStringQuotes().getFirst()) {
        String field = components.get(response.variables().getFirst());
        String preQuote = byteConstant(bytes, response.literals().getFirst() + "\"");
        String sufQuote = byteConstant(bytes, "\"" + response.literals().getLast());
        String nullFull = byteConstant(bytes, response.literals().getFirst() + "null" + response.literals().getLast());
        line(support, 2, "String val = response.%s();", field);
        line(support, 2, "if (val == null) {");
        line(support, 3, "ctx.sendJsonBytes(%s, 0, %s.length);", nullFull, nullFull);
        line(support, 3, "return;");
        line(support, 2, "}");
        line(support, 2, "ctx.sendSingleJsonField(%s, val, %s);", preQuote, sufQuote);
        support.append("    }\n\n");
        return;
    }

    int fixedBytes = response.literals().stream()
            .mapToInt(s -> s.getBytes(StandardCharsets.UTF_8).length).sum();
    line(support, 2, "int pos = ctx.beginJson(%d);", fixedBytes + response.variables().size() * 24 + 8);
    for (int i = 0; i < response.literals().size(); i++) {
        String fragment = response.literals().get(i);
        if (!fragment.isEmpty()) {
            String c = byteConstant(bytes, fragment);
            line(support, 2, "pos = ctx.writeBytes(pos, %s);", c);
        }
        if (i < response.variables().size()) {
            String accessor = "response." + components.get(response.variables().get(i)) + "()";
            if (response.inStringQuotes().get(i)) {
                line(support, 2, "pos = ctx.writeJsonStringContent(pos, Objects.requireNonNull(%s));", accessor);
            } else {
                line(support, 2, "pos = ctx.writeJsonString(pos, %s);", accessor);
            }
        }
    }
    line(support, 2, "ctx.finishJson(pos);");
    support.append("    }\n\n");
}

private static Map<String, Capture> captures(Endpoint endpoint) {
    var counts = new LinkedHashMap<String, Integer>();
    if (endpoint.isDynamicPath()) {
        for (PathSegment seg : endpoint.dynamicPath()) {
            if (seg.capture() != null && seg.capture().variable() != null) {
                counts.merge(seg.capture().variable(), 1, Integer::sum);
            }
        }
    }
    for (List<RequestField> fields : List.of(endpoint.headers(), endpoint.query(), endpoint.form())) {
        for (RequestField field : fields) {
            String variable = field.value().variable();
            if (variable != null) counts.merge(variable, 1, Integer::sum);
        }
    }
    for (JsonFieldSpec jf : endpoint.jsonFields()) {
        if (jf.value().variable() != null) {
            counts.merge(jf.value().variable(), 1, Integer::sum);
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

private static String uniqueTypeName(String base, Set<String> used) {
    String name = base;
    for (int suffix = 2; !used.add(name); suffix++) {
        name = base + suffix;
    }
    return name;
}

private static void emitParser(StringBuilder out, Endpoint endpoint, Map<String, Capture> captures,
                               Map<String, String> bytes) {
    var unorderedHelpers = new StringBuilder();
    String retType = captures.isEmpty() ? "void" : "String[]";
    line(out, 1, "private static %s parse%s(RequestCtx ctx) throws IOException {",
            retType, endpoint.requestType());
    if (!captures.isEmpty()) {
        boolean anyRepeated = captures.values().stream().anyMatch(Capture::repeated);
        line(out, 2, "String[] v = ctx.caps(%d, %s);", captures.size(), anyRepeated ? "true" : "false");
    }

    if (endpoint.isDynamicPath()) {
        List<PathSegment> segs = endpoint.dynamicPath();
        for (int i = 0; i < segs.size(); i++) {
            PathSegment seg = segs.get(i);
            if (seg.capture() != null && !seg.capture().fixed()) {
                Template t = seg.capture();
                String pre = t.prefix().isEmpty() ? "null" : byteConstant(bytes, t.prefix());
                String suf = t.suffix().isEmpty() ? "null" : byteConstant(bytes, t.suffix());
                Capture cap = captures.get(t.variable());
                emitCapture(out, 2, cap, "ctx.capturePathSeg(" + i + ", " + pre + ", " + suf + ")");
            }
        }
    }

    // Validate Content-Type FIRST if present so wrong media type returns 415 before other 400 checks if ordered,
    // wait: preserve exact header declaration order from .http!
    for (RequestField header : endpoint.headers()) {
        String rawName = header.name();
        String normName = normalizeHeaderName(rawName);
        String lowerBytes = byteConstant(bytes, rawName.toLowerCase(Locale.ROOT));
        Template expected = header.value();
        if (rawName.equalsIgnoreCase("Content-Type")) {
            String lowerExpected = byteConstant(bytes, expected.prefix().toLowerCase(Locale.ROOT));
            if (expected.prefix().contains(";")) {
                line(out, 2, "if (!ctx.checkHeaderIgnoreCase(%s, %s, %s, %s)) throw UNSUPPORTED_MEDIA_TYPE;",
                        literal(normName), lowerBytes, literal(expected.prefix()), lowerExpected);
            } else {
                line(out, 2, "if (!ctx.checkMediaType(%s, %s)) throw UNSUPPORTED_MEDIA_TYPE;",
                        lowerExpected, literal(expected.prefix()));
            }
        } else if (expected.fixed()) {
            String valBytes = byteConstant(bytes, expected.prefix());
            line(out, 2, "if (!ctx.checkFixedHeader(%s, %s, %s, %s)) throw BAD_REQUEST;",
                    literal(normName), lowerBytes, literal(expected.prefix()), valBytes);
        } else {
            Capture cap = captures.get(expected.variable());
            int slot = cap.index() < 16 ? cap.index() : -1;
            String preBytes = expected.prefix().isEmpty() ? "null" : byteConstant(bytes, expected.prefix());
            String sufBytes = expected.suffix().isEmpty() ? "null" : byteConstant(bytes, expected.suffix());
            String expr = "ctx.captureHeader(" + literal(normName) + ", " + lowerBytes + ", "
                    + literal(expected.prefix()) + ", " + preBytes + ", "
                    + literal(expected.suffix()) + ", " + sufBytes + ", " + slot + ")";
            emitCapture(out, 2, cap, expr);
        }
    }

    if (endpoint.query().isEmpty()) {
        line(out, 2, "ctx.requireEmptyQuery();");
    } else {
        line(out, 2, "ctx.prepareQuery();");
        emitFields(out, unorderedHelpers, endpoint.name() + "Query", endpoint.query(),
                "ctx.qStart", "ctx.qEnd", captures, bytes);
    }

    if (!endpoint.form().isEmpty()) {
        line(out, 2, "ctx.ensureBody();");
        emitFields(out, unorderedHelpers, endpoint.name() + "Form", endpoint.form(),
                "ctx.bodyStart", "ctx.bodyEnd", captures, bytes);
    } else if (!endpoint.jsonFields().isEmpty()) {
        line(out, 2, "ctx.ensureBody();");
        emitJsonFields(out, endpoint.jsonFields(), captures, bytes);
    } else if (endpoint.body() != null) {
        line(out, 2, "ctx.ensureBody();");
        emitByteValue(out, 2, endpoint.body(), "ctx.buf", "ctx.bodyStart", "ctx.bodyEnd", captures, bytes, true);
    } else {
        line(out, 2, "ctx.requireEmptyBody();");
    }

    if (!captures.isEmpty()) {
        line(out, 2, "return v;");
    }
    out.append("    }\n\n").append(unorderedHelpers);
}

private static void emitFields(StringBuilder out, StringBuilder unorderedHelpers, String helperSuffix,
                               List<RequestField> fields, String startExpr, String endExpr,
                               Map<String, Capture> captures, Map<String, String> bytes) {
    int groups = (fields.size() + Long.SIZE - 1) / Long.SIZE;
    boolean canSpeculateOrder = groups == 1 && fields.size() <= 64
            && fields.stream().allMatch(f -> isSimpleFormKey(f.name())
                    && (!f.value().fixed()
                            ? f.value().prefix().isEmpty() && f.value().suffix().isEmpty()
                              && !captures.get(f.value().variable()).repeated()
                            : isSimpleFormLiteral(f.value().prefix())));

    String unorderedName = "parseUnordered_" + helperSuffix;

    out.append("        {\n");
    line(out, 3, "byte[] data = ctx.buf;");
    line(out, 3, "int start = %s;", startExpr);
    line(out, 3, "int limit = %s;", endExpr);
    line(out, 3, "if (start == limit || data[limit - 1] == '&') throw BAD_REQUEST;");

    if (canSpeculateOrder) {
        line(out, 3, "int p = start;");
        line(out, 3, "long seen0 = 0L;");
        line(out, 3, "ordered: {");
        for (int i = 0; i < fields.size(); i++) {
            RequestField f = fields.get(i);
            boolean last = (i == fields.size() - 1);
            long bit = 1L << i;
            if (f.value().fixed()) {
                String token = f.name() + "=" + f.value().prefix() + (last ? "" : "&");
                byte[] tokBytes = token.getBytes(StandardCharsets.US_ASCII);
                if (last) {
                    line(out, 4, "if (limit - p != %d || !(%s)) break ordered;",
                            tokBytes.length, inlineByteMatch("data", "p", tokBytes, bytes));
                } else {
                    line(out, 4, "if (limit - p < %d || !(%s)) break ordered;",
                            tokBytes.length, inlineByteMatch("data", "p", tokBytes, bytes));
                    line(out, 4, "p += %d;", tokBytes.length);
                    line(out, 4, "seen0 |= %s;", longLiteral(bit));
                }
            } else {
                String keyEq = f.name() + "=";
                byte[] keyEqBytes = keyEq.getBytes(StandardCharsets.US_ASCII);
                Capture cap = captures.get(f.value().variable());
                int slot = cap.index() < 16 ? cap.index() : -1;
                line(out, 4, "if (limit - p < %d || !(%s)) break ordered;",
                        keyEqBytes.length, inlineByteMatch("data", "p", keyEqBytes, bytes));
                line(out, 4, "String s%d = ctx.scanForm(data, p + %d, limit, %s, %d);",
                        i, keyEqBytes.length, last ? "true" : "false", slot);
                line(out, 4, "if (s%d == null) throw BAD_REQUEST;", i);
                line(out, 4, "v[%d] = s%d;", cap.index(), i);
                if (!last) {
                    line(out, 4, "p = ctx.pos;");
                    line(out, 4, "seen0 |= %s;", longLiteral(bit));
                }
            }
        }
        line(out, 4, "seen0 = -1L;");
        line(out, 3, "}");
        boolean hasAnyCap = fields.stream().anyMatch(f -> !f.value().fixed());
        line(out, 3, "if (seen0 != -1L) {");
        if (hasAnyCap) {
            line(out, 4, "%s(ctx, data, p, limit, seen0, v);", unorderedName);
        } else {
            line(out, 4, "%s(ctx, data, p, limit, seen0);", unorderedName);
        }
        line(out, 3, "}");
        out.append("        }\n");

        emitUnorderedHelper(unorderedHelpers, unorderedName, fields, captures, bytes, hasAnyCap);
        return;
    }

    for (int group = 0; group < groups; group++) {
        line(out, 3, "long seen%d = 0;", group);
    }
    emitGeneralFormLoop(out, 3, "start", fields, captures, bytes, "v");
    for (int group = 0; group < groups; group++) {
        int size = Math.min(Long.SIZE, fields.size() - group * Long.SIZE);
        long full = -1L >>> (Long.SIZE - size);
        line(out, 3, "if (seen%d != %s) throw BAD_REQUEST;", group, longLiteral(full));
    }
    out.append("        }\n");
}

private static void emitUnorderedHelper(StringBuilder out, String helperName, List<RequestField> fields,
                                        Map<String, Capture> captures, Map<String, String> bytes,
                                        boolean hasCaptures) {
    String params = hasCaptures
            ? "RequestCtx ctx, byte[] data, int startPos, int limit, long seen0, String[] out"
            : "RequestCtx ctx, byte[] data, int startPos, int limit, long seen0";
    line(out, 1, "private static void %s(%s) {", helperName, params);
    emitGeneralFormLoop(out, 2, "startPos", fields, captures, bytes, "out");
    int size = fields.size();
    long full = -1L >>> (Long.SIZE - size);
    line(out, 2, "if (seen0 != %s) throw BAD_REQUEST;", longLiteral(full));
    out.append("    }\n\n");
}

private static void emitGeneralFormLoop(StringBuilder out, int indent, String initStart,
                                        List<RequestField> fields, Map<String, Capture> captures,
                                        Map<String, String> bytes, String arrayTarget) {
    var byLength = new TreeMap<Integer, List<Integer>>();
    var constants = new ArrayList<String>();
    for (int i = 0; i < fields.size(); i++) {
        String key = fields.get(i).name();
        byLength.computeIfAbsent(key.getBytes(StandardCharsets.UTF_8).length, _ -> new ArrayList<>()).add(i);
        constants.add(byteConstant(bytes, key));
    }
    line(out, indent, "for (int start = %s; start < limit; ) {", initStart);
    line(out, indent + 1, "int end = start;");
    line(out, indent + 1, "int equal = -1;");
    line(out, indent + 1, "while (end < limit && data[end] != '&') {");
    line(out, indent + 2, "if (data[end] == '=' && equal < 0) equal = end;");
    line(out, indent + 2, "end++;");
    line(out, indent + 1, "}");
    line(out, indent + 1, "if (equal <= start) throw BAD_REQUEST;");
    line(out, indent + 1, "int keyEnd = decodeForm(data, start, equal);");
    line(out, indent + 1, "int valueStart = equal + 1;");
    line(out, indent + 1, "int valueEnd = decodeForm(data, valueStart, end);");
    line(out, indent + 1, "switch (keyEnd - start) {");
    for (var entry : byLength.entrySet()) {
        line(out, indent + 2, "case %d -> {", entry.getKey());
        for (int field : entry.getValue()) {
            byte[] keyBytes = fields.get(field).name().getBytes(StandardCharsets.UTF_8);
            line(out, indent + 3, "if (%s) {", inlineByteMatch("data", "start", keyBytes, bytes));
            int group = field / Long.SIZE;
            String bit = longLiteral(1L << (field % Long.SIZE));
            line(out, indent + 4, "if ((seen%d & %s) != 0) throw BAD_REQUEST;", group, bit);
            line(out, indent + 4, "seen%d |= %s;", group, bit);
            emitByteValueTarget(out, indent + 4, fields.get(field).value(), "data", "valueStart", "valueEnd",
                    captures, bytes, arrayTarget);
            line(out, indent + 4, "start = end + 1;");
            line(out, indent + 4, "continue;");
            line(out, indent + 3, "}");
        }
        line(out, indent + 3, "throw BAD_REQUEST;");
        line(out, indent + 2, "}");
    }
    line(out, indent + 2, "default -> throw BAD_REQUEST;");
    line(out, indent + 1, "}");
    line(out, indent, "}");
}

private static void emitJsonFields(StringBuilder out, List<JsonFieldSpec> jsonFields,
                                   Map<String, Capture> captures, Map<String, String> bytes) {
    int groups = (jsonFields.size() + Long.SIZE - 1) / Long.SIZE;
    out.append("        {\n");
    line(out, 3, "ctx.jsonInit();");
    if (jsonFields.isEmpty()) {
        line(out, 3, "ctx.jsonExpectEmptyObject();");
        out.append("        }\n");
        return;
    }
    for (int g = 0; g < groups; g++) {
        line(out, 3, "long seen%d = 0L;", g);
    }
    line(out, 3, "ctx.jsonExpect('{');");
    line(out, 3, "if (ctx.jsonTake('}')) throw BAD_REQUEST;");
    line(out, 3, "do {");
    line(out, 4, "String key = ctx.jsonReadString();");
    line(out, 4, "ctx.jsonExpect(':');");
    line(out, 4, "switch (key) {");
    for (int i = 0; i < jsonFields.size(); i++) {
        JsonFieldSpec jf = jsonFields.get(i);
        int group = i / Long.SIZE;
        String bit = longLiteral(1L << (i % Long.SIZE));
        line(out, 5, "case %s -> {", literal(jf.key()));
        line(out, 6, "if ((seen%d & %s) != 0) throw BAD_REQUEST;", group, bit);
        line(out, 6, "seen%d |= %s;", group, bit);
        Template t = jf.value();
        if (t.fixed()) {
            if (jf.stringValue()) {
                line(out, 6, "if (!%s.equals(ctx.jsonReadString())) throw BAD_REQUEST;", literal(t.prefix()));
            } else {
                line(out, 6, "ctx.jsonExpectRaw(%s);", byteConstant(bytes, t.prefix()));
            }
        } else {
            Capture cap = captures.get(t.variable());
            String expr = t.prefix().isEmpty() && t.suffix().isEmpty()
                    ? "ctx.jsonReadString()"
                    : "capture(ctx.jsonReadString(), " + literal(t.prefix()) + ", " + literal(t.suffix()) + ")";
            emitCapture(out, 6, cap, expr);
        }
        line(out, 5, "}");
    }
    line(out, 5, "default -> throw BAD_REQUEST;");
    line(out, 4, "}");
    line(out, 3, "} while (ctx.jsonMoreObject());");
    line(out, 3, "ctx.jsonFinish();");
    for (int g = 0; g < groups; g++) {
        int size = Math.min(Long.SIZE, jsonFields.size() - g * Long.SIZE);
        long full = -1L >>> (Long.SIZE - size);
        line(out, 3, "if (seen%d != %s) throw BAD_REQUEST;", g, longLiteral(full));
    }
    out.append("        }\n");
}

private static void emitByteValue(StringBuilder out, int indent, Template expected,
                                  String data, String start, String end, Map<String, Capture> captures,
                                  Map<String, String> bytes, boolean rawBodyCheck) {
    emitByteValueTarget(out, indent, expected, data, start, end, captures, bytes, null);
}

private static void emitByteValueTarget(StringBuilder out, int indent, Template expected,
                                        String data, String start, String end, Map<String, Capture> captures,
                                        Map<String, String> bytes, String arrayTarget) {
    if (expected.fixed()) {
        if (expected.prefix().isEmpty()) {
            line(out, indent, "if (%s != %s) throw BAD_REQUEST;", start, end);
        } else {
            byte[] prefBytes = expected.prefix().getBytes(StandardCharsets.UTF_8);
            line(out, indent, "if (%s - %s != %d || !(%s)) throw BAD_REQUEST;",
                    end, start, prefBytes.length, inlineByteMatch(data, start, prefBytes, bytes));
        }
        return;
    }
    String prefix = expected.prefix().isEmpty() ? "null" : byteConstant(bytes, expected.prefix());
    String suffix = expected.suffix().isEmpty() ? "null" : byteConstant(bytes, expected.suffix());
    Capture cap = captures.get(expected.variable());
    int slot = cap.index() < 16 ? cap.index() : -1;
    String expression = "null".equals(prefix) && "null".equals(suffix)
            ? "ctx.utf8(" + data + ", " + start + ", " + end + ", " + slot + ")"
            : "ctx.captureBytes(" + data + ", " + start + ", " + end + ", " + prefix + ", " + suffix + ", " + slot + ")";
    if (arrayTarget != null) {
        int idx = cap.index();
        if (cap.repeated()) {
            line(out, indent, "%s[%d] = sameValue(%s[%d], %s);", arrayTarget, idx, arrayTarget, idx, expression);
        } else {
            line(out, indent, "%s[%d] = %s;", arrayTarget, idx, expression);
        }
    } else {
        emitCapture(out, indent, cap, expression);
    }
}

private static void emitCapture(StringBuilder out, int indent, Capture capture, String expression) {
    int index = capture.index();
    if (capture.repeated()) {
        line(out, indent, "v[%d] = sameValue(v[%d], %s);", index, index, expression);
    } else {
        line(out, indent, "v[%d] = %s;", index, expression);
    }
}

private static String inlineByteMatch(String arr, String off, byte[] b, Map<String, String> bytes) {
    int len = b.length;
    if (len == 0) return "true";
    if (len == 1) return arr + "[" + off + "] == " + b[0];
    var bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
    if (len == 2) {
        return "(short) SHORT_LE.get(" + arr + ", " + off + ") == (short) " + (int) bb.getShort(0);
    }
    if (len == 3) {
        return "(short) SHORT_LE.get(" + arr + ", " + off + ") == (short) " + (int) bb.getShort(0)
                + " && " + arr + "[" + off + " + 2] == " + b[2];
    }
    if (len == 4) {
        return "(int) INT_LE.get(" + arr + ", " + off + ") == " + intLiteral(bb.getInt(0));
    }
    if (len <= 7) {
        return "(int) INT_LE.get(" + arr + ", " + off + ") == " + intLiteral(bb.getInt(0))
                + " && (int) INT_LE.get(" + arr + ", " + off + " + " + (len - 4) + ") == "
                + intLiteral(bb.getInt(len - 4));
    }
    if (len == 8) {
        return "(long) LONG_LE.get(" + arr + ", " + off + ") == " + longLiteral(bb.getLong(0));
    }
    if (len <= 15) {
        return "(long) LONG_LE.get(" + arr + ", " + off + ") == " + longLiteral(bb.getLong(0))
                + " && (long) LONG_LE.get(" + arr + ", " + off + " + " + (len - 8) + ") == "
                + longLiteral(bb.getLong(len - 8));
    }
    if (len == 16) {
        return "(long) LONG_LE.get(" + arr + ", " + off + ") == " + longLiteral(bb.getLong(0))
                + " && (long) LONG_LE.get(" + arr + ", " + off + " + 8) == " + longLiteral(bb.getLong(8));
    }
    if (len <= 23) {
        return "(long) LONG_LE.get(" + arr + ", " + off + ") == " + longLiteral(bb.getLong(0))
                + " && (long) LONG_LE.get(" + arr + ", " + off + " + 8) == " + longLiteral(bb.getLong(8))
                + " && (long) LONG_LE.get(" + arr + ", " + off + " + " + (len - 8) + ") == "
                + longLiteral(bb.getLong(len - 8));
    }
    String c = bytes.computeIfAbsent(new String(b, StandardCharsets.UTF_8), _ -> "BYTES_" + bytes.size());
    return "matches(" + arr + ", " + off + ", " + c + ")";
}

private static String byteConstant(Map<String, String> bytes, String value) {
    return bytes.computeIfAbsent(value, _ -> "BYTES_" + bytes.size());
}

private static String intLiteral(int value) {
    return "0x" + Integer.toHexString(value);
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
                    this(createFastServer(address, handler), handler);
                }

                /** Registers the root handler on the supplied server. Closing this wrapper stops that server. */
                public SERVER_TYPE(HttpServer server, Handler handler) {
                    this.handler = Objects.requireNonNull(handler, "handler");
                    this.server = Objects.requireNonNull(server, "server");
                    if (server instanceof FastHttpServer fast && fast.tryAttachDirect(this)) {
                        fast.registerDirectRoot(this::handle);
                    } else {
                        this.server.createContext("/", this::handle);
                    }
                }

                private static HttpServer createFastServer(InetSocketAddress address, Handler handler) throws IOException {
                    Objects.requireNonNull(handler, "handler");
                    return new FastHttpServer(address, 0);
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

                public static final class Provider extends HttpServerProvider {
                    public Provider() {
                    }

                    @Override
                    public HttpServer createHttpServer(InetSocketAddress addr, int backlog) throws IOException {
                        return new FastHttpServer(addr, backlog);
                    }

                    @Override
                    public HttpsServer createHttpsServer(InetSocketAddress addr, int backlog) throws IOException {
                        return new FastHttpsServer(addr, backlog);
                    }
                }

            """;

private static final String SERVER_CORE = """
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

                private static final VarHandle SHORT_LE = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.LITTLE_ENDIAN);
                private static final VarHandle INT_LE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
                private static final VarHandle LONG_LE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

                private static final InvalidRequest BAD_REQUEST = new InvalidRequest(400);
                private static final InvalidRequest TOO_LARGE = new InvalidRequest(413);
                private static final InvalidRequest UNSUPPORTED_MEDIA_TYPE = new InvalidRequest(415);
                private static final int MAX_BODY_BYTES = 1024 * 1024;
                private static final int MAX_HEADER_BYTES = 65536;
                private static final int OUT_HEADROOM = 128;
                private static final List<String> JSON_CONTENT_TYPE = List.of("application/json");
                private static final System.Logger LOG = System.getLogger("Generated HTTP server");

                private void handle(HttpExchange exchange) throws IOException {
                    int idx = ((int) Thread.currentThread().threadId() & (POOL_SIZE - 1));
                    Scratch s = POOL[idx];
                    boolean leased = s.busy.compareAndSet(false, true);
                    if (!leased) s = new Scratch();
                    try (exchange) {
                        s.initExchange(exchange);
                        try {
                            dispatch(s);
                        } catch (InvalidRequest failure) {
                            s.drainExchangeQuietly();
                            s.sendStatusEmpty(failure.status);
                        } catch (IOException | RuntimeException failure) {
                            LOG.log(System.Logger.Level.ERROR, "Request failed", failure);
                            s.drainExchangeQuietly();
                            s.sendStatusEmpty(500);
                        }
                    } finally {
                        s.resetExchange();
                        if (leased) s.busy.set(false);
                    }
                }

                void handleDirect(RequestCtx conn) throws IOException {
                    try {
                        dispatch(conn);
                    } catch (InvalidRequest failure) {
                        conn.sendStatusEmpty(failure.status);
                    } catch (IOException | RuntimeException failure) {
                        LOG.log(System.Logger.Level.ERROR, "Request failed", failure);
                        conn.sendStatusEmpty(500);
                    }
                }

                private static final class InvalidRequest extends RuntimeException {
                    private static final long serialVersionUID = 1L;
                    final int status;

                    private InvalidRequest(int status) {
                        super(null, null, false, false);
                        this.status = status;
                    }
                }

            """;

private static final String RUNTIME_CTX = """
                private static final int POOL_SIZE = 64;
                private static final Scratch[] POOL = new Scratch[POOL_SIZE];
                private static final String[] ASCII_1 = new String[128];
                private static final byte[] HEX_LOWER = "0123456789abcdef".getBytes(US_ASCII);
                private static final byte[] CONTINUE_100 = "HTTP/1.1 100 Continue\\r\\n\\r\\n".getBytes(US_ASCII);
                private static final byte[] HDR_CT_PREFIX = "Content-Type: ".getBytes(US_ASCII);
                private static final byte[] HDR_CL_PREFIX = "Content-Length: ".getBytes(US_ASCII);
                private static final byte[] HDR_CONN_CLOSE = "Connection: close\\r\\n".getBytes(US_ASCII);
                private static final DateTimeFormatter HTTP_DATE_FMT =
                        DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
                private static volatile DateSnapshot CURRENT_DATE = DateSnapshot.create(System.currentTimeMillis() / 1000L);

                static {
                    for (int i = 0; i < POOL_SIZE; i++) POOL[i] = new Scratch();
                    for (int i = 0; i < 128; i++) ASCII_1[i] = String.valueOf((char) i);
                }

                private static DateSnapshot dateSnapshot() {
                    long sec = System.currentTimeMillis() / 1000L;
                    DateSnapshot snap = CURRENT_DATE;
                    if (snap.epochSecond != sec) {
                        snap = DateSnapshot.create(sec);
                        CURRENT_DATE = snap;
                    }
                    return snap;
                }

                private static final class DateSnapshot {
                    final long epochSecond;
                    final byte[] resp204;
                    final byte[] json200Prefix;
                    final byte[] dateLine;
                    final byte[] err400;
                    final byte[] err404;
                    final byte[] err405Prefix;
                    final byte[] err413Close;
                    final byte[] err415;
                    final byte[] err500;

                    private DateSnapshot(long sec, String dateStr) {
                        this.epochSecond = sec;
                        this.dateLine = ("Date: " + dateStr + "\\r\\n").getBytes(US_ASCII);
                        this.resp204 = ("HTTP/1.1 204 No Content\\r\\nDate: " + dateStr + "\\r\\n\\r\\n").getBytes(US_ASCII);
                        this.json200Prefix = ("HTTP/1.1 200 OK\\r\\nDate: " + dateStr
                                + "\\r\\nContent-Type: application/json\\r\\nContent-Length: ").getBytes(US_ASCII);
                        this.err400 = ("HTTP/1.1 400 Bad Request\\r\\nDate: " + dateStr
                                + "\\r\\nContent-Length: 0\\r\\n\\r\\n").getBytes(US_ASCII);
                        this.err404 = ("HTTP/1.1 404 Not Found\\r\\nDate: " + dateStr
                                + "\\r\\nContent-Length: 0\\r\\n\\r\\n").getBytes(US_ASCII);
                        this.err405Prefix = ("HTTP/1.1 405 Method Not Allowed\\r\\nDate: " + dateStr + "\\r\\n").getBytes(US_ASCII);
                        this.err413Close = ("HTTP/1.1 413 Payload Too Large\\r\\nDate: " + dateStr
                                + "\\r\\nConnection: close\\r\\nContent-Length: 0\\r\\n\\r\\n").getBytes(US_ASCII);
                        this.err415 = ("HTTP/1.1 415 Unsupported Media Type\\r\\nDate: " + dateStr
                                + "\\r\\nContent-Length: 0\\r\\n\\r\\n").getBytes(US_ASCII);
                        this.err500 = ("HTTP/1.1 500 Internal Server Error\\r\\nDate: " + dateStr
                                + "\\r\\nContent-Length: 0\\r\\n\\r\\n").getBytes(US_ASCII);
                    }

                    static DateSnapshot create(long sec) {
                        String d = HTTP_DATE_FMT.format(ZonedDateTime.ofInstant(Instant.ofEpochSecond(sec), ZoneOffset.UTC));
                        return new DateSnapshot(sec, d);
                    }
                }

                private static boolean matches(byte[] data, int start, byte[] expected) {
                    return Arrays.equals(data, start, start + expected.length, expected, 0, expected.length);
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

                abstract static class RequestCtx {
                    byte[] buf = new byte[8192];
                    byte[] outBuf = new byte[4096];
                    char[] charBuf = new char[256];
                    int methodStart;
                    int methodEnd;
                    int pathStart;
                    int pathEnd;
                    int rawQueryStart = -1;
                    int rawQueryEnd = -1;
                    int qStart;
                    int qEnd;
                    int bodyStart;
                    int bodyEnd;
                    int pos;
                    boolean headRequest;

                    // Per-context 16-slot x 32-byte ASCII string cache
                    private final byte[] slotBytes = new byte[16 * 32];
                    private final int[] slotLen = new int[16];
                    private final String[] slotStr = new String[16];
                    private String[] tmpCaps;
                    private int[] segStarts;
                    private int[] segEnds;

                    // JSON cursor state
                    private int jPos;
                    private int jLimit;

                    abstract void ensureBody() throws IOException;
                    abstract void requireEmptyBody() throws IOException;
                    abstract void requireEmptyQuery();
                    abstract void prepareQuery();
                    abstract boolean checkMediaType(byte[] expectedLower, String expectedStr);
                    abstract boolean checkHeaderIgnoreCase(String normName, byte[] lowerName, String expectedStr, byte[] expectedLower);
                    abstract boolean checkFixedHeader(String normName, byte[] lowerName, String expectedStr, byte[] expectedBytes);
                    abstract String captureHeader(String normName, byte[] lowerName, String prefix, byte[] prefixBytes,
                                                  String suffix, byte[] suffixBytes, int slot);
                    abstract void send204() throws IOException;
                    abstract void sendStatusEmpty(int status) throws IOException;
                    abstract void sendMethodNotAllowed(List<String> allowList, byte[] allowTailBytes) throws IOException;
                    abstract void sendJsonBytes(byte[] src, int off, int len) throws IOException;
                    abstract void sendCustomResponse(Response response) throws IOException;

                    final String[] caps(int size, boolean clear) {
                        String[] t = tmpCaps;
                        if (t == null || t.length < size) {
                            t = new String[Math.max(16, size)];
                            tmpCaps = t;
                        } else if (clear) {
                            Arrays.fill(t, 0, size, null);
                        }
                        return t;
                    }

                    final String scanForm(byte[] data, int start, int limit, boolean last, int slot) {
                        int p = start;
                        byte neg = 0;
                        boolean encoded = false;
                        while (p < limit) {
                            byte b = data[p];
                            if (b == '&') {
                                if (last) return null;
                                this.pos = p + 1;
                                if (!encoded && neg >= 0) {
                                    return asciiString(data, start, p - start, slot);
                                }
                                int vEnd = decodeForm(data, start, p);
                                return utf8(data, start, vEnd, -1);
                            }
                            if (b == '+' || b == '%') encoded = true;
                            neg |= b;
                            p++;
                        }
                        if (!last) return null;
                        this.pos = p;
                        if (!encoded && neg >= 0) {
                            return asciiString(data, start, p - start, slot);
                        }
                        int vEnd = decodeForm(data, start, p);
                        return utf8(data, start, vEnd, -1);
                    }

                    final String asciiString(byte[] data, int start, int len, int slot) {
                        if (len == 0) return "";
                        if (len == 1) return ASCII_1[data[start] & 0x7F];
                        if (slot >= 0 && len <= 32) {
                            int base = slot << 5;
                            if (slotLen[slot] == len && Arrays.equals(data, start, start + len, slotBytes, base, base + len)) {
                                return slotStr[slot];
                            }
                            String s = new String(data, start, len, ISO_8859_1);
                            System.arraycopy(data, start, slotBytes, base, len);
                            slotLen[slot] = len;
                            slotStr[slot] = s;
                            return s;
                        }
                        return new String(data, start, len, ISO_8859_1);
                    }

                    final String utf8(byte[] data, int start, int end, int slot) {
                        int len = end - start;
                        if (len == 0) return "";
                        byte neg = 0;
                        for (int i = start; i < end; i++) {
                            neg |= data[i];
                        }
                        if (neg >= 0) {
                            return asciiString(data, start, len, slot);
                        }
                        return decodeUtf8Strict(data, start, end);
                    }

                    private String decodeUtf8Strict(byte[] data, int start, int end) {
                        int maxChars = end - start;
                        char[] chars = charBuf;
                        if (chars.length < maxChars) {
                            chars = new char[maxChars];
                            charBuf = chars;
                        }
                        int cp = 0;
                        int i = start;
                        while (i < end) {
                            int b1 = data[i++];
                            if (b1 >= 0) {
                                chars[cp++] = (char) b1;
                            } else if ((b1 & 0xE0) == 0xC0) {
                                if (b1 < (byte) 0xC2 || i >= end) throw BAD_REQUEST;
                                int b2 = data[i++];
                                if ((b2 & 0xC0) != 0x80) throw BAD_REQUEST;
                                chars[cp++] = (char) (((b1 & 0x1F) << 6) | (b2 & 0x3F));
                            } else if ((b1 & 0xF0) == 0xE0) {
                                if (i + 1 >= end) throw BAD_REQUEST;
                                int b2 = data[i++];
                                int b3 = data[i++];
                                if ((b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80) throw BAD_REQUEST;
                                if ((b1 == (byte) 0xE0 && (b2 & 0xFF) < 0xA0)
                                        || (b1 == (byte) 0xED && (b2 & 0xFF) >= 0xA0)) throw BAD_REQUEST;
                                chars[cp++] = (char) (((b1 & 0x0F) << 12) | ((b2 & 0x3F) << 6) | (b3 & 0x3F));
                            } else if ((b1 & 0xF8) == 0xF0) {
                                if (b1 > (byte) 0xF4 || i + 2 >= end) throw BAD_REQUEST;
                                int b2 = data[i++];
                                int b3 = data[i++];
                                int b4 = data[i++];
                                if ((b2 & 0xC0) != 0x80 || (b3 & 0xC0) != 0x80 || (b4 & 0xC0) != 0x80) throw BAD_REQUEST;
                                int codePoint = ((b1 & 0x07) << 18) | ((b2 & 0x3F) << 12)
                                        | ((b3 & 0x3F) << 6) | (b4 & 0x3F);
                                if (codePoint < 0x10000 || codePoint > 0x10FFFF) throw BAD_REQUEST;
                                codePoint -= 0x10000;
                                chars[cp++] = (char) (0xD800 | (codePoint >>> 10));
                                chars[cp++] = (char) (0xDC00 | (codePoint & 0x3FF));
                            } else {
                                throw BAD_REQUEST;
                            }
                        }
                        return new String(chars, 0, cp);
                    }

                    final String captureBytes(byte[] data, int start, int end, byte[] prefix, byte[] suffix, int slot) {
                        int first = start + (prefix == null ? 0 : prefix.length);
                        int last = end - (suffix == null ? 0 : suffix.length);
                        if (first > last || (prefix != null && !matches(data, start, prefix))
                                || (suffix != null && !matches(data, last, suffix))) throw BAD_REQUEST;
                        return utf8(data, first, last, slot);
                    }

                    final boolean matchPathSegments(int expectedCount) {
                        int s = pathStart;
                        int e = pathEnd;
                        if (s >= e || buf[s] != '/') return false;
                        s++;
                        if (segStarts == null || segStarts.length < expectedCount) {
                            segStarts = new int[Math.max(8, expectedCount)];
                            segEnds = new int[Math.max(8, expectedCount)];
                        }
                        int count = 0;
                        int cur = s;
                        for (int i = s; i <= e; i++) {
                            if (i == e || buf[i] == '/') {
                                if (count == expectedCount) return false;
                                segStarts[count] = cur;
                                segEnds[count] = i;
                                count++;
                                cur = i + 1;
                            }
                        }
                        return count == expectedCount;
                    }

                    final boolean pathSegEquals(int idx, byte[] expected) {
                        int s = segStarts[idx];
                        int e = segEnds[idx];
                        if (e - s == expected.length && matches(buf, s, expected)) return true;
                        byte[] copy = Arrays.copyOfRange(buf, s, e);
                        int decEnd = decodePercentOnly(copy, 0, copy.length);
                        return decEnd == expected.length && matches(copy, 0, expected);
                    }

                    final String capturePathSeg(int idx, byte[] prefix, byte[] suffix) {
                        int s = segStarts[idx];
                        int e = segEnds[idx];
                        for (int i = s; i < e; i++) {
                            if (buf[i] == '%') {
                                byte[] copy = Arrays.copyOfRange(buf, s, e);
                                int decEnd = decodePercentOnly(copy, 0, copy.length);
                                return captureBytes(copy, 0, decEnd, prefix, suffix, -1);
                            }
                        }
                        return captureBytes(buf, s, e, prefix, suffix, -1);
                    }

                    private static int decodePercentOnly(byte[] data, int start, int end) {
                        int read = start;
                        while (read < end && data[read] != '%') read++;
                        int write = read;
                        while (read < end) {
                            byte v = data[read++];
                            if (v == '%') {
                                if (end - read < 2) throw BAD_REQUEST;
                                int hi = hex(data[read++]);
                                int lo = hex(data[read++]);
                                if ((hi | lo) < 0) throw BAD_REQUEST;
                                v = (byte) ((hi << 4) | lo);
                            }
                            data[write++] = v;
                        }
                        return write;
                    }

                    // Fast single-pass JSON response writers into outBuf[OUT_HEADROOM..]
                    final void sendSingleJsonField(byte[] preQuote, String val, byte[] sufQuote) throws IOException {
                        int valLen = val.length();
                        int minCap = OUT_HEADROOM + preQuote.length + valLen + sufQuote.length + 16;
                        byte[] out = ensureOut(0, minCap);
                        int p = OUT_HEADROOM;
                        System.arraycopy(preQuote, 0, out, p, preQuote.length);
                        p += preQuote.length;
                        for (int i = 0; i < valLen; i++) {
                            char c = val.charAt(i);
                            if (c >= 0x20 && c <= 0x7F && c != '"' && c != '\\\\') {
                                out[p++] = (byte) c;
                            } else {
                                p = writeJsonStringSlow(p, val, i, valLen);
                                out = outBuf;
                                break;
                            }
                        }
                        out = ensureOut(p, sufQuote.length);
                        System.arraycopy(sufQuote, 0, out, p, sufQuote.length);
                        p += sufQuote.length;
                        sendJsonBytes(out, OUT_HEADROOM, p - OUT_HEADROOM);
                    }

                    final int beginJson(int estimatedBytes) {
                        ensureOut(0, OUT_HEADROOM + estimatedBytes);
                        return OUT_HEADROOM;
                    }

                    final int writeBytes(int p, byte[] src) {
                        byte[] out = ensureOut(p, src.length);
                        System.arraycopy(src, 0, out, p, src.length);
                        return p + src.length;
                    }

                    final int writeJsonString(int p, String val) {
                        if (val == null) {
                            byte[] out = ensureOut(p, 4);
                            out[p] = 'n';
                            out[p + 1] = 'u';
                            out[p + 2] = 'l';
                            out[p + 3] = 'l';
                            return p + 4;
                        }
                        int n = val.length();
                        byte[] out = ensureOut(p, n + 2);
                        out[p++] = '"';
                        p = writeJsonStringContent(p, val);
                        out = ensureOut(p, 1);
                        out[p++] = '"';
                        return p;
                    }

                    final int writeJsonStringContent(int p, String val) {
                        int n = val.length();
                        byte[] out = ensureOut(p, n);
                        for (int i = 0; i < n; i++) {
                            char c = val.charAt(i);
                            if (c >= 0x20 && c <= 0x7F && c != '"' && c != '\\\\') {
                                out[p++] = (byte) c;
                            } else {
                                return writeJsonStringSlow(p, val, i, n);
                            }
                        }
                        return p;
                    }

                    private int writeJsonStringSlow(int p, String val, int i, int n) {
                        byte[] out = ensureOut(p, (n - i) * 6);
                        for (; i < n; i++) {
                            if (out.length - p < 6) {
                                out = ensureOut(p, (n - i) * 6 + 6);
                            }
                            char ch = val.charAt(i);
                            if (ch >= 0x20 && ch <= 0x7F && ch != '"' && ch != '\\\\') {
                                out[p++] = (byte) ch;
                            } else if (ch == '"' || ch == '\\\\') {
                                out[p++] = '\\\\';
                                out[p++] = (byte) ch;
                            } else if (ch == '\\b') {
                                out[p++] = '\\\\';
                                out[p++] = 'b';
                            } else if (ch == '\\f') {
                                out[p++] = '\\\\';
                                out[p++] = 'f';
                            } else if (ch == '\\n') {
                                out[p++] = '\\\\';
                                out[p++] = 'n';
                            } else if (ch == '\\r') {
                                out[p++] = '\\\\';
                                out[p++] = 'r';
                            } else if (ch == '\\t') {
                                out[p++] = '\\\\';
                                out[p++] = 't';
                            } else if (ch < 0x20 || Character.isSurrogate(ch)) {
                                if (Character.isHighSurrogate(ch) && i + 1 < n && Character.isLowSurrogate(val.charAt(i + 1))) {
                                    int cp = Character.toCodePoint(ch, val.charAt(++i));
                                    out[p++] = (byte) (0xF0 | (cp >>> 18));
                                    out[p++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
                                    out[p++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
                                    out[p++] = (byte) (0x80 | (cp & 0x3F));
                                } else {
                                    out[p++] = '\\\\';
                                    out[p++] = 'u';
                                    out[p++] = HEX_LOWER[(ch >>> 12) & 15];
                                    out[p++] = HEX_LOWER[(ch >>> 8) & 15];
                                    out[p++] = HEX_LOWER[(ch >>> 4) & 15];
                                    out[p++] = HEX_LOWER[ch & 15];
                                }
                            } else if (ch < 0x800) {
                                out[p++] = (byte) (0xC0 | (ch >>> 6));
                                out[p++] = (byte) (0x80 | (ch & 0x3F));
                            } else {
                                out[p++] = (byte) (0xE0 | (ch >>> 12));
                                out[p++] = (byte) (0x80 | ((ch >>> 6) & 0x3F));
                                out[p++] = (byte) (0x80 | (ch & 0x3F));
                            }
                        }
                        return p;
                    }

                    final void finishJson(int endPos) throws IOException {
                        sendJsonBytes(outBuf, OUT_HEADROOM, endPos - OUT_HEADROOM);
                    }

                    final byte[] ensureOut(int used, int extra) {
                        int req = used + extra;
                        if (Integer.compareUnsigned(req, outBuf.length) > 0) {
                            if (req < 0) throw new IllegalStateException("Response too large");
                            int doubled = outBuf.length >= (Integer.MAX_VALUE >> 1) ? Integer.MAX_VALUE : outBuf.length << 1;
                            outBuf = Arrays.copyOf(outBuf, Math.max(doubled, req));
                        }
                        return outBuf;
                    }

                    // Minimal JSON request cursor helpers
                    final void jsonInit() {
                        jPos = bodyStart;
                        jLimit = bodyEnd;
                    }

                    private void jsonSkipWs() {
                        while (jPos < jLimit) {
                            byte b = buf[jPos];
                            if (b == ' ' || b == '\\n' || b == '\\r' || b == '\\t') jPos++;
                            else break;
                        }
                    }

                    final void jsonExpect(char c) {
                        jsonSkipWs();
                        if (jPos >= jLimit || buf[jPos] != (byte) c) throw BAD_REQUEST;
                        jPos++;
                    }

                    final boolean jsonTake(char c) {
                        jsonSkipWs();
                        if (jPos < jLimit && buf[jPos] == (byte) c) {
                            jPos++;
                            return true;
                        }
                        return false;
                    }

                    final void jsonExpectEmptyObject() {
                        jsonExpect('{');
                        jsonExpect('}');
                        jsonFinish();
                    }

                    final boolean jsonMoreObject() {
                        jsonSkipWs();
                        if (jPos >= jLimit) throw BAD_REQUEST;
                        byte b = buf[jPos++];
                        if (b == ',') return true;
                        if (b == '}') return false;
                        throw BAD_REQUEST;
                    }

                    final void jsonFinish() {
                        jsonSkipWs();
                        if (jPos != jLimit) throw BAD_REQUEST;
                    }

                    final void jsonExpectRaw(byte[] expected) {
                        jsonSkipWs();
                        if (jLimit - jPos < expected.length || !matches(buf, jPos, expected)) throw BAD_REQUEST;
                        jPos += expected.length;
                    }

                    final String jsonReadString() {
                        jsonExpect('"');
                        int start = jPos;
                        byte neg = 0;
                        while (jPos < jLimit) {
                            byte b = buf[jPos++];
                            if (b == '"') {
                                return neg >= 0
                                        ? asciiString(buf, start, jPos - 1 - start, -1)
                                        : decodeUtf8Strict(buf, start, jPos - 1);
                            }
                            if (b == '\\\\') {
                                return jsonReadStringEscaped(start);
                            }
                            if ((b & 0xFF) < 0x20) throw BAD_REQUEST;
                            neg |= b;
                        }
                        throw BAD_REQUEST;
                    }

                    private String jsonReadStringEscaped(int firstPartStart) {
                        var sb = new StringBuilder();
                        int escPos = jPos - 1;
                        if (escPos > firstPartStart) {
                            sb.append(utf8(buf, firstPartStart, escPos, -1));
                        }
                        while (true) {
                            if (jPos >= jLimit) throw BAD_REQUEST;
                            byte esc = buf[jPos++];
                            switch (esc) {
                                case '"', '\\\\', '/' -> sb.append((char) esc);
                                case 'b' -> sb.append('\\b');
                                case 'f' -> sb.append('\\f');
                                case 'n' -> sb.append('\\n');
                                case 'r' -> sb.append('\\r');
                                case 't' -> sb.append('\\t');
                                case 'u' -> {
                                    if (jLimit - jPos < 4) throw BAD_REQUEST;
                                    int u = 0;
                                    for (int k = 0; k < 4; k++) {
                                        int h = hex(buf[jPos++]);
                                        if (h < 0) throw BAD_REQUEST;
                                        u = (u << 4) | h;
                                    }
                                    sb.append((char) u);
                                }
                                default -> throw BAD_REQUEST;
                            }
                            int segStart = jPos;
                            while (true) {
                                if (jPos >= jLimit) throw BAD_REQUEST;
                                byte b = buf[jPos++];
                                if (b == '"') {
                                    if (jPos - 1 > segStart) sb.append(utf8(buf, segStart, jPos - 1, -1));
                                    return sb.toString();
                                }
                                if (b == '\\\\') {
                                    if (jPos - 1 > segStart) sb.append(utf8(buf, segStart, jPos - 1, -1));
                                    break;
                                }
                                if ((b & 0xFF) < 0x20) throw BAD_REQUEST;
                            }
                        }
                    }
                }
            """;

private static final String RUNTIME_CONN = """
                // Fallback HttpExchange adapter (zero-alloc via 64-slot Scratch pool)
                static final class Scratch extends RequestCtx {
                    final AtomicBoolean busy = new AtomicBoolean();
                    private HttpExchange exchange;
                    private Headers reqHeaders;
                    private String rawQuery;
                    private boolean bodyLoaded;

                    void initExchange(HttpExchange ex) {
                        this.exchange = ex;
                        this.reqHeaders = ex.getRequestHeaders();
                        this.bodyLoaded = false;
                        URI uri = ex.getRequestURI();
                        String method = ex.getRequestMethod();
                        String rawPath = uri.getRawPath();
                        if (rawPath == null || rawPath.isEmpty()) rawPath = "/";
                        this.rawQuery = uri.getRawQuery();
                        this.headRequest = "HEAD".equals(method);

                        int mLen = method.length();
                        int pLen = rawPath.length();
                        if (mLen + pLen > buf.length) {
                            buf = new byte[mLen + pLen + 1024];
                        }
                        int w = 0;
                        for (int i = 0; i < mLen; i++) buf[w++] = (byte) method.charAt(i);
                        this.methodStart = 0;
                        this.methodEnd = mLen;
                        this.pathStart = mLen;
                        boolean asciiPath = true;
                        for (int i = 0; i < pLen; i++) {
                            char c = rawPath.charAt(i);
                            if (c >= 0x80) { asciiPath = false; break; }
                            buf[w++] = (byte) c;
                        }
                        if (!asciiPath) {
                            byte[] pb = rawPath.getBytes(UTF_8);
                            if (mLen + pb.length > buf.length) buf = Arrays.copyOf(buf, mLen + pb.length + 1024);
                            System.arraycopy(pb, 0, buf, mLen, pb.length);
                            w = mLen + pb.length;
                        }
                        this.pathEnd = w;
                    }

                    void resetExchange() {
                        this.exchange = null;
                        this.reqHeaders = null;
                        this.rawQuery = null;
                    }

                    void drainExchangeQuietly() {
                        if (bodyLoaded || exchange == null) return;
                        try {
                            InputStream in = exchange.getRequestBody();
                            while (in.read(buf, 0, Math.min(buf.length, 4096)) > 0) {
                                // drain small request body to preserve keep-alive
                            }
                            bodyLoaded = true;
                        } catch (IOException ignored) {
                        }
                    }

                    @Override
                    void requireEmptyQuery() {
                        if (rawQuery != null && !rawQuery.isEmpty()) throw BAD_REQUEST;
                    }

                    @Override
                    void prepareQuery() {
                        if (rawQuery == null) throw BAD_REQUEST;
                        int qLen = rawQuery.length();
                        int base = pathEnd;
                        boolean ascii = true;
                        if (base + qLen <= buf.length) {
                            for (int i = 0; i < qLen; i++) {
                                char c = rawQuery.charAt(i);
                                if (c >= 0x80) { ascii = false; break; }
                                buf[base + i] = (byte) c;
                            }
                        } else {
                            ascii = false;
                        }
                        if (ascii) {
                            qStart = base;
                            qEnd = base + qLen;
                        } else {
                            byte[] qb = rawQuery.getBytes(UTF_8);
                            if (base + qb.length > buf.length) {
                                buf = Arrays.copyOf(buf, base + qb.length + 1024);
                            }
                            System.arraycopy(qb, 0, buf, base, qb.length);
                            qStart = base;
                            qEnd = base + qb.length;
                        }
                    }

                    @Override
                    void ensureBody() throws IOException {
                        if (bodyLoaded) return;
                        bodyLoaded = true;
                        InputStream in = exchange.getRequestBody();
                        int offset = Math.max(pathEnd, qEnd);
                        int pos = offset;
                        boolean checkedCl = false;
                        while (true) {
                            if (pos == buf.length) {
                                if (!checkedCl) {
                                    checkedCl = true;
                                    checkExchangeContentLength();
                                }
                                int currentLen = pos - offset;
                                if (currentLen > MAX_BODY_BYTES) throw TOO_LARGE;
                                int nextCap = Math.min(offset + MAX_BODY_BYTES + 2, buf.length << 1);
                                if (nextCap <= buf.length) nextCap = offset + MAX_BODY_BYTES + 2;
                                buf = Arrays.copyOf(buf, nextCap);
                            }
                            int maxRead = Math.min(buf.length - pos, (MAX_BODY_BYTES + 1) - (pos - offset));
                            if (maxRead <= 0) {
                                int extra = in.read(buf, 0, 1);
                                if (extra != -1) throw TOO_LARGE;
                                break;
                            }
                            int r = in.read(buf, pos, maxRead);
                            if (r < 0) break;
                            pos += r;
                        }
                        if (pos - offset > MAX_BODY_BYTES) throw TOO_LARGE;
                        bodyStart = offset;
                        bodyEnd = pos;
                    }

                    private void checkExchangeContentLength() {
                        String cl = singleHeader("Content-length");
                        if (cl != null) {
                            long v;
                            try {
                                v = Long.parseLong(cl.strip());
                            } catch (NumberFormatException e) {
                                throw BAD_REQUEST;
                            }
                            if (v < 0) throw BAD_REQUEST;
                            if (v > MAX_BODY_BYTES) throw TOO_LARGE;
                        }
                    }

                    @Override
                    void requireEmptyBody() throws IOException {
                        bodyLoaded = true;
                        if (exchange.getRequestBody().read(buf, pathEnd, 1) != -1) throw BAD_REQUEST;
                    }

                    private String singleHeader(String normName) {
                        List<String> values = reqHeaders.get(normName);
                        if (values == null) return null;
                        if (values.size() != 1) throw BAD_REQUEST;
                        return values.getFirst();
                    }

                    @Override
                    boolean checkMediaType(byte[] expectedLower, String expectedStr) {
                        String actual = singleHeader("Content-type");
                        if (actual == null) return false;
                        if (expectedStr.equals(actual)) return true;
                        int end = actual.indexOf(';');
                        if (end < 0) return expectedStr.equalsIgnoreCase(actual);
                        while (end > 0 && (actual.charAt(end - 1) == ' ' || actual.charAt(end - 1) == '\\t')) end--;
                        return end == expectedStr.length() && actual.regionMatches(true, 0, expectedStr, 0, end);
                    }

                    @Override
                    boolean checkHeaderIgnoreCase(String normName, byte[] lowerName, String expectedStr, byte[] expectedLower) {
                        return expectedStr.equalsIgnoreCase(singleHeader(normName));
                    }

                    @Override
                    boolean checkFixedHeader(String normName, byte[] lowerName, String expectedStr, byte[] expectedBytes) {
                        return expectedStr.equals(singleHeader(normName));
                    }

                    @Override
                    String captureHeader(String normName, byte[] lowerName, String prefix, byte[] prefixBytes,
                                         String suffix, byte[] suffixBytes, int slot) {
                        return capture(singleHeader(normName), prefix, suffix);
                    }

                    @Override
                    void send204() throws IOException {
                        exchange.sendResponseHeaders(204, -1);
                    }

                    @Override
                    void sendStatusEmpty(int status) throws IOException {
                        exchange.sendResponseHeaders(status, -1);
                    }

                    @Override
                    void sendMethodNotAllowed(List<String> allowList, byte[] allowTailBytes) throws IOException {
                        exchange.getResponseHeaders().put("Allow", allowList);
                        exchange.sendResponseHeaders(405, -1);
                    }

                    @Override
                    void sendJsonBytes(byte[] src, int off, int len) throws IOException {
                        exchange.getResponseHeaders().put("Content-type", JSON_CONTENT_TYPE);
                        if (headRequest && len > 0) {
                            exchange.getResponseHeaders().set("Content-length", Integer.toString(len));
                            exchange.sendResponseHeaders(200, -1);
                            return;
                        }
                        exchange.sendResponseHeaders(200, len == 0 ? -1 : len);
                        if (len > 0) exchange.getResponseBody().write(src, off, len);
                    }

                    @Override
                    void sendCustomResponse(Response response) throws IOException {
                        byte[] body = response.body();
                        int length = body == null ? 0 : body.length;
                        if (response.contentType() != null) {
                            exchange.getResponseHeaders().set("Content-type", response.contentType());
                        }
                        int st = response.status();
                        if (st == 204 || st == 205 || st == 304) {
                            length = 0;
                        }
                        if (headRequest && length > 0) {
                            exchange.getResponseHeaders().set("Content-length", Integer.toString(length));
                            length = 0;
                        }
                        exchange.sendResponseHeaders(st, length == 0 ? -1 : length);
                        if (length > 0) exchange.getResponseBody().write(body);
                    }
                }

                // Direct zero-allocation HTTP/1.1 connection engine
                private static final class Conn extends RequestCtx {
                    private static final int MAX_HEADERS = 64;
                    private InputStream in;
                    private OutputStream out;
                    private int inStart;
                    private int inEnd;
                    private final int[] hNameStart = new int[MAX_HEADERS];
                    private final int[] hNameEnd = new int[MAX_HEADERS];
                    private final int[] hValStart = new int[MAX_HEADERS];
                    private final int[] hValEnd = new int[MAX_HEADERS];
                    private int hdrCount;
                    private long contentLength;
                    private boolean chunked;
                    private boolean keepAlive;
                    private boolean expectContinue;
                    private boolean bodyReady;
                    private boolean responseSent;

                    void serve(Socket socket, SERVER_TYPE directServer, FastHttpServer httpServer) {
                        try (socket) {
                            socket.setTcpNoDelay(true);
                            this.in = socket.getInputStream();
                            this.out = socket.getOutputStream();
                            this.inStart = 0;
                            this.inEnd = 0;
                            while (!httpServer.stopped) {
                                if (!readRequestHeaders()) return;
                                this.responseSent = false;
                                if (directServer != null && httpServer.isPureDirect()) {
                                    directServer.handleDirect(this);
                                } else {
                                    httpServer.dispatchFallback(this, socket);
                                }
                                if (!finishRequestBodyAndKeepAlive()) return;
                            }
                        } catch (IOException ignored) {
                        }
                    }

                    private boolean readRequestHeaders() throws IOException {
                        if (inStart > 0) {
                            int rem = inEnd - inStart;
                            if (rem > 0) {
                                System.arraycopy(buf, inStart, buf, 0, rem);
                            }
                            inStart = 0;
                            inEnd = rem;
                        }
                        int scanFrom = 0;
                        int headerEnd = -1;
                        while (true) {
                            for (int i = scanFrom, limit = inEnd - 4; i <= limit; i++) {
                                if (buf[i + 3] > '\\r') {
                                    i += 3;
                                    continue;
                                }
                                if ((int) INT_LE.get(buf, i) == 0x0a0d0a0d) {
                                    headerEnd = i + 4;
                                    break;
                                }
                            }
                            if (headerEnd >= 0) break;
                            scanFrom = Math.max(0, inEnd - 3);
                            if (inEnd >= MAX_HEADER_BYTES) {
                                writeRaw(dateSnapshot().err400, true);
                                return false;
                            }
                            if (inEnd == buf.length) {
                                buf = Arrays.copyOf(buf, Math.min(MAX_HEADER_BYTES + 4096, buf.length << 1));
                            }
                            int r = in.read(buf, inEnd, buf.length - inEnd);
                            if (r < 0) {
                                if (inEnd > 0) writeRaw(dateSnapshot().err400, true);
                                return false;
                            }
                            inEnd += r;
                        }

                        if (!parseHead(headerEnd)) {
                            writeRaw(dateSnapshot().err400, true);
                            return false;
                        }
                        return true;
                    }

                    private boolean parseHead(int headerEnd) {
                        byte[] b = buf;
                        int p = 0;
                        while (p < headerEnd - 4 && b[p] == '\\r' && b[p + 1] == '\\n') p += 2;
                        int mStart = p;
                        while (p < headerEnd && b[p] != ' ' && b[p] != '\\r' && b[p] != '\\n') p++;
                        if (p == mStart || b[p] != ' ') return false;
                        this.methodStart = mStart;
                        this.methodEnd = p;
                        this.headRequest = (p - mStart == 4 && b[mStart] == 'H' && b[mStart + 1] == 'E'
                                && b[mStart + 2] == 'A' && b[mStart + 3] == 'D');
                        p++;

                        int tStart = p;
                        int qMark = -1;
                        while (p < headerEnd && b[p] != ' ' && b[p] != '\\r' && b[p] != '\\n') {
                            byte ch = b[p];
                            if (ch == '#' || (ch & 0xFF) <= 0x20) return false;
                            if (ch == '?' && qMark < 0) qMark = p;
                            p++;
                        }
                        if (p == tStart || b[p] != ' ') return false;
                        int tEnd = p;
                        p++;

                        // HTTP-version: HTTP/1.1 or HTTP/1.0
                        if (headerEnd - p < 10 || b[p] != 'H' || b[p + 1] != 'T' || b[p + 2] != 'T'
                                || b[p + 3] != 'P' || b[p + 4] != '/' || b[p + 5] != '1' || b[p + 6] != '.') {
                            return false;
                        }
                        byte minor = b[p + 7];
                        if (minor != '1' && minor != '0') return false;
                        boolean http11 = (minor == '1');
                        p += 8;
                        if (b[p] != '\\r' || b[p + 1] != '\\n') return false;
                        p += 2;

                        int routeEnd = qMark < 0 ? tEnd : qMark;
                        if (b[tStart] == '/') {
                            this.pathStart = tStart;
                            this.pathEnd = routeEnd;
                        } else {
                            // Support RFC 9112 absolute-form: http(s)://authority/path
                            int s = tStart;
                            if (routeEnd - s >= 7 && (b[s] | 0x20) == 'h' && (b[s + 1] | 0x20) == 't'
                                    && (b[s + 2] | 0x20) == 't' && (b[s + 3] | 0x20) == 'p') {
                                s += 4;
                                if (s < routeEnd && (b[s] | 0x20) == 's') s++;
                                if (routeEnd - s < 3 || b[s] != ':' || b[s + 1] != '/' || b[s + 2] != '/') return false;
                                s += 3;
                                int slash = s;
                                while (slash < routeEnd && b[slash] != '/') slash++;
                                if (slash == s) return false;
                                if (slash == routeEnd) {
                                    b[tStart] = '/';
                                    this.pathStart = tStart;
                                    this.pathEnd = tStart + 1;
                                } else {
                                    this.pathStart = slash;
                                    this.pathEnd = routeEnd;
                                }
                            } else {
                                return false;
                            }
                        }
                        if (qMark < 0) {
                            this.rawQueryStart = -1;
                            this.rawQueryEnd = -1;
                        } else {
                            this.rawQueryStart = qMark + 1;
                            this.rawQueryEnd = tEnd;
                        }

                        this.hdrCount = 0;
                        this.contentLength = -1L;
                        this.chunked = false;
                        this.keepAlive = http11;
                        this.expectContinue = false;
                        this.bodyReady = false;

                        while (p < headerEnd - 2) {
                            int lineEnd = p;
                            int colon = -1;
                            while (lineEnd < headerEnd - 1) {
                                byte ch = b[lineEnd];
                                if (ch == '\\r') {
                                    if (b[lineEnd + 1] != '\\n') return false;
                                    break;
                                }
                                if (ch == '\\n') return false;
                                if (colon < 0) {
                                    if (ch == ':') colon = lineEnd;
                                    else if (ch <= 0x20 || ch == 0x7F) return false;
                                }
                                lineEnd++;
                            }
                            if (colon <= p) return false;
                            int vs = colon + 1;
                            int ve = lineEnd;
                            while (vs < ve && (b[vs] == ' ' || b[vs] == '\\t')) vs++;
                            while (ve > vs && (b[ve - 1] == ' ' || b[ve - 1] == '\\t')) ve--;

                            int nLen = colon - p;
                            int firstLower = b[p] | 0x20;
                            if (nLen == 14 && firstLower == 'c' && asciiEqIgnoreCase(b, p, HDR_CONTENT_LENGTH)) {
                                if (chunked) return false;
                                long cl = parseDigits(b, vs, ve);
                                if (cl < 0 || (contentLength >= 0 && contentLength != cl)) return false;
                                contentLength = cl;
                            } else if (nLen == 17 && firstLower == 't' && asciiEqIgnoreCase(b, p, HDR_TRANSFER_ENCODING)) {
                                if (contentLength >= 0) return false;
                                if (ve - vs == 7 && asciiEqIgnoreCase(b, vs, VAL_CHUNKED)) {
                                    chunked = true;
                                } else {
                                    return false;
                                }
                            } else if (nLen == 10 && firstLower == 'c' && asciiEqIgnoreCase(b, p, HDR_CONNECTION)) {
                                if (containsTokenIgnoreCase(b, vs, ve, VAL_CLOSE)) {
                                    keepAlive = false;
                                } else if (!http11 && containsTokenIgnoreCase(b, vs, ve, VAL_KEEP_ALIVE)) {
                                    keepAlive = true;
                                }
                            } else if (nLen == 6 && firstLower == 'e' && asciiEqIgnoreCase(b, p, HDR_EXPECT)) {
                                if (ve - vs == 12 && asciiEqIgnoreCase(b, vs, VAL_100_CONTINUE)) {
                                    expectContinue = true;
                                }
                            }

                            if (hdrCount == MAX_HEADERS) return false;
                            hNameStart[hdrCount] = p;
                            hNameEnd[hdrCount] = colon;
                            hValStart[hdrCount] = vs;
                            hValEnd[hdrCount] = ve;
                            hdrCount++;
                            p = lineEnd + 2;
                        }

                        this.bodyStart = headerEnd;
                        if (!chunked) {
                            long cl = contentLength < 0 ? 0L : contentLength;
                            if (cl == 0L) {
                                this.bodyEnd = headerEnd;
                                this.bodyReady = true;
                                this.inStart = headerEnd;
                            } else if (cl <= MAX_BODY_BYTES && inEnd - headerEnd >= cl) {
                                this.bodyEnd = headerEnd + (int) cl;
                                this.bodyReady = true;
                                this.inStart = this.bodyEnd;
                            } else {
                                this.bodyEnd = headerEnd;
                            }
                        } else {
                            this.bodyEnd = headerEnd;
                        }
                        return true;
                    }

                    private boolean finishRequestBodyAndKeepAlive() throws IOException {
                        if (!keepAlive) return false;
                        if (bodyReady) return true;
                        if (chunked || contentLength > 16384L) {
                            return false;
                        }
                        int targetEnd = bodyStart + (int) contentLength;
                        while (inEnd < targetEnd) {
                            if (targetEnd > buf.length) {
                                buf = Arrays.copyOf(buf, targetEnd);
                            }
                            int r = in.read(buf, inEnd, targetEnd - inEnd);
                            if (r < 0) return false;
                            inEnd += r;
                        }
                        inStart = targetEnd;
                        bodyReady = true;
                        return true;
                    }

                    @Override
                    void requireEmptyQuery() {
                        if (rawQueryStart >= 0 && rawQueryEnd > rawQueryStart) throw BAD_REQUEST;
                    }

                    @Override
                    void prepareQuery() {
                        if (rawQueryStart < 0) throw BAD_REQUEST;
                        this.qStart = rawQueryStart;
                        this.qEnd = rawQueryEnd;
                    }

                    @Override
                    void ensureBody() throws IOException {
                        if (bodyReady) return;
                        if (expectContinue) {
                            expectContinue = false;
                            out.write(CONTINUE_100);
                            out.flush();
                        }
                        if (!chunked) {
                            if (contentLength > MAX_BODY_BYTES) {
                                keepAlive = false;
                                throw TOO_LARGE;
                            }
                            int needed = bodyStart + (int) contentLength;
                            if (needed > buf.length) {
                                buf = Arrays.copyOf(buf, needed);
                            }
                            while (inEnd < needed) {
                                int r = in.read(buf, inEnd, needed - inEnd);
                                if (r < 0) {
                                    keepAlive = false;
                                    throw BAD_REQUEST;
                                }
                                inEnd += r;
                            }
                            this.bodyEnd = needed;
                            this.inStart = needed;
                            this.bodyReady = true;
                        } else {
                            readChunkedBody();
                        }
                    }

                    private void readChunkedBody() throws IOException {
                        int cursor = bodyStart;
                        int writePos = bodyStart;
                        int totalDecoded = 0;
                        // Preserve any trailing pipelined bytes cleanly via scratch stream
                        var decoded = new ByteArrayOutputStream(256);
                        while (true) {
                            int crlf = findCrlf(cursor);
                            int semi = cursor;
                            while (semi < crlf && buf[semi] != ';') semi++;
                            if (semi == cursor) { keepAlive = false; throw BAD_REQUEST; }
                            long chunkSize = 0;
                            for (int i = cursor; i < semi; i++) {
                                int h = hex(buf[i]);
                                if (h < 0 || chunkSize > MAX_BODY_BYTES) { keepAlive = false; throw BAD_REQUEST; }
                                chunkSize = (chunkSize << 4) | h;
                            }
                            cursor = crlf + 2;
                            if (chunkSize == 0) {
                                // Read trailers until empty CRLF line
                                while (true) {
                                    int tEnd = findCrlf(cursor);
                                    if (tEnd == cursor) {
                                        cursor += 2;
                                        break;
                                    }
                                    cursor = tEnd + 2;
                                }
                                break;
                            }
                            totalDecoded += (int) chunkSize;
                            if (totalDecoded > MAX_BODY_BYTES) {
                                keepAlive = false;
                                throw TOO_LARGE;
                            }
                            ensureInBytes(cursor + (int) chunkSize + 2);
                            decoded.write(buf, cursor, (int) chunkSize);
                            cursor += (int) chunkSize;
                            if (buf[cursor] != '\\r' || buf[cursor + 1] != '\\n') {
                                keepAlive = false;
                                throw BAD_REQUEST;
                            }
                            cursor += 2;
                        }
                        int remPipelined = inEnd - cursor;
                        byte[] bodyBytes = decoded.toByteArray();
                        int required = bodyStart + bodyBytes.length + remPipelined;
                        if (required > buf.length) {
                            buf = Arrays.copyOf(buf, required);
                        }
                        if (remPipelined > 0) {
                            System.arraycopy(buf, cursor, buf, bodyStart + bodyBytes.length, remPipelined);
                        }
                        System.arraycopy(bodyBytes, 0, buf, bodyStart, bodyBytes.length);
                        this.bodyEnd = writePos + bodyBytes.length;
                        this.inStart = this.bodyEnd;
                        this.inEnd = this.bodyEnd + remPipelined;
                        this.bodyReady = true;
                    }

                    private int findCrlf(int from) throws IOException {
                        int p = from;
                        while (true) {
                            while (p <= inEnd - 2) {
                                if (buf[p] == '\\r' && buf[p + 1] == '\\n') return p;
                                p++;
                            }
                            ensureInBytes(inEnd + 1);
                        }
                    }

                    private void ensureInBytes(int minEnd) throws IOException {
                        if (minEnd > buf.length) {
                            buf = Arrays.copyOf(buf, Math.max(minEnd, buf.length << 1));
                        }
                        while (inEnd < minEnd) {
                            int r = in.read(buf, inEnd, buf.length - inEnd);
                            if (r < 0) {
                                keepAlive = false;
                                throw BAD_REQUEST;
                            }
                            inEnd += r;
                        }
                    }

                    @Override
                    void requireEmptyBody() throws IOException {
                        if (chunked) {
                            ensureBody();
                            if (bodyEnd > bodyStart) throw BAD_REQUEST;
                        } else if (contentLength > 0) {
                            throw BAD_REQUEST;
                        }
                    }

                    private int findSingleHeader(byte[] lowerName) {
                        int nLen = lowerName.length;
                        byte first = lowerName[0];
                        int found = -1;
                        for (int i = 0; i < hdrCount; i++) {
                            int hs = hNameStart[i];
                            if (hNameEnd[i] - hs == nLen && (buf[hs] | 0x20) == first && asciiEqIgnoreCase(buf, hs, lowerName)) {
                                if (found >= 0) throw BAD_REQUEST;
                                found = i;
                            }
                        }
                        return found;
                    }

                    @Override
                    boolean checkMediaType(byte[] expectedLower, String expectedStr) {
                        int idx = findSingleHeader(HDR_CONTENT_TYPE);
                        if (idx < 0) return false;
                        int vs = hValStart[idx];
                        int ve = hValEnd[idx];
                        int semi = vs;
                        while (semi < ve && buf[semi] != ';') semi++;
                        int end = semi;
                        while (end > vs && (buf[end - 1] == ' ' || buf[end - 1] == '\\t')) end--;
                        return end - vs == expectedLower.length && asciiEqIgnoreCase(buf, vs, expectedLower);
                    }

                    @Override
                    boolean checkHeaderIgnoreCase(String normName, byte[] lowerName, String expectedStr, byte[] expectedLower) {
                        int idx = findSingleHeader(lowerName);
                        if (idx < 0) return false;
                        int vs = hValStart[idx];
                        int ve = hValEnd[idx];
                        return ve - vs == expectedLower.length && asciiEqIgnoreCase(buf, vs, expectedLower);
                    }

                    @Override
                    boolean checkFixedHeader(String normName, byte[] lowerName, String expectedStr, byte[] expectedBytes) {
                        int idx = findSingleHeader(lowerName);
                        if (idx < 0) return false;
                        int vs = hValStart[idx];
                        int ve = hValEnd[idx];
                        return ve - vs == expectedBytes.length && matches(buf, vs, expectedBytes);
                    }

                    @Override
                    String captureHeader(String normName, byte[] lowerName, String prefix, byte[] prefixBytes,
                                         String suffix, byte[] suffixBytes, int slot) {
                        int idx = findSingleHeader(lowerName);
                        if (idx < 0) throw BAD_REQUEST;
                        return captureBytes(buf, hValStart[idx], hValEnd[idx], prefixBytes, suffixBytes, slot);
                    }

                    private void writeRaw(byte[] raw, boolean forceClose) throws IOException {
                        if (responseSent) return;
                        responseSent = true;
                        if (forceClose) keepAlive = false;
                        out.write(raw);
                    }

                    @Override
                    void send204() throws IOException {
                        if (responseSent) return;
                        responseSent = true;
                        DateSnapshot snap = dateSnapshot();
                        if (keepAlive) {
                            out.write(snap.resp204);
                        } else {
                            sendCustomHeadersAndBody(204, null, null, 0, 0);
                        }
                    }

                    @Override
                    void sendStatusEmpty(int status) throws IOException {
                        if (responseSent) return;
                        DateSnapshot snap = dateSnapshot();
                        if (status == 413 || !bodyReady && (chunked || contentLength > 16384L)) {
                            keepAlive = false;
                        }
                        if (keepAlive) {
                            switch (status) {
                                case 204 -> { responseSent = true; out.write(snap.resp204); return; }
                                case 400 -> { responseSent = true; out.write(snap.err400); return; }
                                case 404 -> { responseSent = true; out.write(snap.err404); return; }
                                case 415 -> { responseSent = true; out.write(snap.err415); return; }
                                case 500 -> { responseSent = true; out.write(snap.err500); return; }
                                default -> { }
                            }
                        } else if (status == 413) {
                            responseSent = true;
                            out.write(snap.err413Close);
                            return;
                        }
                        sendCustomHeadersAndBody(status, null, null, 0, 0);
                    }

                    @Override
                    void sendMethodNotAllowed(List<String> allowList, byte[] allowTailBytes) throws IOException {
                        if (responseSent) return;
                        responseSent = true;
                        DateSnapshot snap = dateSnapshot();
                        if (!bodyReady && (chunked || contentLength > 16384L)) keepAlive = false;
                        byte[] pre = snap.err405Prefix;
                        int extra = keepAlive ? 0 : HDR_CONN_CLOSE.length;
                        byte[] ob = ensureOut(0, pre.length + extra + allowTailBytes.length);
                        int p = 0;
                        System.arraycopy(pre, 0, ob, p, pre.length);
                        p += pre.length;
                        if (!keepAlive) {
                            System.arraycopy(HDR_CONN_CLOSE, 0, ob, p, HDR_CONN_CLOSE.length);
                            p += HDR_CONN_CLOSE.length;
                        }
                        System.arraycopy(allowTailBytes, 0, ob, p, allowTailBytes.length);
                        p += allowTailBytes.length;
                        out.write(ob, 0, p);
                    }

                    @Override
                    void sendJsonBytes(byte[] src, int off, int len) throws IOException {
                        if (responseSent) return;
                        DateSnapshot snap = dateSnapshot();
                        if (keepAlive && !headRequest && src == outBuf && off == OUT_HEADROOM) {
                            responseSent = true;
                            // Backward splice of HTTP/1.1 200 OK headers right in front of OUT_HEADROOM!
                            int cur = OUT_HEADROOM;
                            outBuf[--cur] = '\\n';
                            outBuf[--cur] = '\\r';
                            outBuf[--cur] = '\\n';
                            outBuf[--cur] = '\\r';
                            int v = len;
                            do {
                                outBuf[--cur] = (byte) ('0' + (v % 10));
                                v /= 10;
                            } while (v > 0);
                            byte[] pre = snap.json200Prefix;
                            cur -= pre.length;
                            System.arraycopy(pre, 0, outBuf, cur, pre.length);
                            out.write(outBuf, cur, (OUT_HEADROOM + len) - cur);
                            return;
                        }
                        if (keepAlive && !headRequest) {
                            responseSent = true;
                            byte[] pre = snap.json200Prefix;
                            byte[] ob = ensureOut(0, pre.length + 16 + len);
                            int p = pre.length;
                            System.arraycopy(pre, 0, ob, 0, p);
                            p = writeIntAscii(ob, p, len);
                            ob[p++] = '\\r';
                            ob[p++] = '\\n';
                            ob[p++] = '\\r';
                            ob[p++] = '\\n';
                            if (len > 0) {
                                System.arraycopy(src, off, ob, p, len);
                                p += len;
                            }
                            out.write(ob, 0, p);
                            return;
                        }
                        sendCustomHeadersAndBody(200, "application/json", src, off, len);
                    }

                    @Override
                    void sendCustomResponse(Response response) throws IOException {
                        byte[] b = response.body();
                        sendCustomHeadersAndBody(response.status(), response.contentType(), b, 0, b == null ? 0 : b.length);
                    }

                    private void sendCustomHeadersAndBody(int status, String contentType, byte[] body, int off, int len)
                            throws IOException {
                        if (responseSent) return;
                        responseSent = true;
                        DateSnapshot snap = dateSnapshot();
                        boolean noBodyStatus = (status == 204 || status == 205 || status == 304);
                        int wireLen = noBodyStatus || headRequest ? 0 : len;
                        int ctLen = contentType == null ? 0 : contentType.length();
                        byte[] ob = ensureOut(0, 128 + ctLen + wireLen);
                        int p = writeStatusLine(ob, 0, status);
                        System.arraycopy(snap.dateLine, 0, ob, p, snap.dateLine.length);
                        p += snap.dateLine.length;
                        if (contentType != null) {
                            System.arraycopy(HDR_CT_PREFIX, 0, ob, p, HDR_CT_PREFIX.length);
                            p += HDR_CT_PREFIX.length;
                            for (int i = 0; i < ctLen; i++) ob[p++] = (byte) contentType.charAt(i);
                            ob[p++] = '\\r';
                            ob[p++] = '\\n';
                        }
                        if (!keepAlive) {
                            System.arraycopy(HDR_CONN_CLOSE, 0, ob, p, HDR_CONN_CLOSE.length);
                            p += HDR_CONN_CLOSE.length;
                        }
                        if (status != 204 && status != 304) {
                            int headerLen = status == 205 ? 0 : len;
                            System.arraycopy(HDR_CL_PREFIX, 0, ob, p, HDR_CL_PREFIX.length);
                            p += HDR_CL_PREFIX.length;
                            p = writeIntAscii(ob, p, headerLen);
                            ob[p++] = '\\r';
                            ob[p++] = '\\n';
                        }
                        ob[p++] = '\\r';
                        ob[p++] = '\\n';
                        if (wireLen > 0) {
                            System.arraycopy(body, off, ob, p, wireLen);
                            p += wireLen;
                        }
                        out.write(ob, 0, p);
                    }

                    Headers toRequestHeaders() {
                        var h = new Headers();
                        for (int i = 0; i < hdrCount; i++) {
                            String name = new String(buf, hNameStart[i], hNameEnd[i] - hNameStart[i], ISO_8859_1);
                            String val = new String(buf, hValStart[i], hValEnd[i] - hValStart[i], ISO_8859_1);
                            h.add(name, val);
                        }
                        return h;
                    }

                    URI toRequestUri() {
                        String p = new String(buf, pathStart, pathEnd - pathStart, ISO_8859_1);
                        if (rawQueryStart < 0) return URI.create(p);
                        String q = new String(buf, rawQueryStart, rawQueryEnd - rawQueryStart, ISO_8859_1);
                        return URI.create(p + "?" + q);
                    }

                    String methodString() {
                        return new String(buf, methodStart, methodEnd - methodStart, ISO_8859_1);
                    }

                    byte[] readAllBodyBytes() throws IOException {
                        if (chunked || contentLength > 0) {
                            ensureBody();
                            return Arrays.copyOfRange(buf, bodyStart, bodyEnd);
                        }
                        return new byte[0];
                    }

                    void writeFallbackExchange(int status, Headers rspHeaders, byte[] body, int len, boolean emptyFlag)
                            throws IOException {
                        if (responseSent) return;
                        responseSent = true;
                        DateSnapshot snap = dateSnapshot();
                        byte[] ob = ensureOut(0, 512 + len);
                        int p = writeStatusLine(ob, 0, status);
                        if (!rspHeaders.containsKey("Date")) {
                            System.arraycopy(snap.dateLine, 0, ob, p, snap.dateLine.length);
                            p += snap.dateLine.length;
                        }
                        if (!keepAlive && !rspHeaders.containsKey("Connection")) {
                            System.arraycopy(HDR_CONN_CLOSE, 0, ob, p, HDR_CONN_CLOSE.length);
                            p += HDR_CONN_CLOSE.length;
                        }
                        if (status != 204 && status != 304 && !rspHeaders.containsKey("Content-length")) {
                            System.arraycopy(HDR_CL_PREFIX, 0, ob, p, HDR_CL_PREFIX.length);
                            p += HDR_CL_PREFIX.length;
                            p = writeIntAscii(ob, p, emptyFlag ? 0 : len);
                            ob[p++] = '\\r';
                            ob[p++] = '\\n';
                        }
                        for (var entry : rspHeaders.entrySet()) {
                            String k = entry.getKey();
                            for (String v : entry.getValue()) {
                                ob = ensureOut(p, k.length() + v.length() + 8 + len);
                                for (int i = 0; i < k.length(); i++) ob[p++] = (byte) k.charAt(i);
                                ob[p++] = ':';
                                ob[p++] = ' ';
                                for (int i = 0; i < v.length(); i++) ob[p++] = (byte) v.charAt(i);
                                ob[p++] = '\\r';
                                ob[p++] = '\\n';
                            }
                        }
                        ob = ensureOut(p, 2 + len);
                        ob[p++] = '\\r';
                        ob[p++] = '\\n';
                        if (!headRequest && status != 204 && status != 205 && status != 304 && len > 0) {
                            System.arraycopy(body, 0, ob, p, len);
                            p += len;
                        }
                        out.write(ob, 0, p);
                    }
                }
            """;

private static final String RUNTIME_SERVER = """
                private static final byte[] HDR_CONTENT_LENGTH = "content-length".getBytes(US_ASCII);
                private static final byte[] HDR_CONTENT_TYPE = "content-type".getBytes(US_ASCII);
                private static final byte[] HDR_TRANSFER_ENCODING = "transfer-encoding".getBytes(US_ASCII);
                private static final byte[] HDR_CONNECTION = "connection".getBytes(US_ASCII);
                private static final byte[] HDR_EXPECT = "expect".getBytes(US_ASCII);
                private static final byte[] VAL_CHUNKED = "chunked".getBytes(US_ASCII);
                private static final byte[] VAL_CLOSE = "close".getBytes(US_ASCII);
                private static final byte[] VAL_KEEP_ALIVE = "keep-alive".getBytes(US_ASCII);
                private static final byte[] VAL_100_CONTINUE = "100-continue".getBytes(US_ASCII);

                private static boolean asciiEqIgnoreCase(byte[] buf, int offset, byte[] lower) {
                    int n = lower.length;
                    for (int i = 0; i < n; i++) {
                        byte b = buf[offset + i];
                        if (b >= 'A' && b <= 'Z') b = (byte) (b + 32);
                        if (b != lower[i]) return false;
                    }
                    return true;
                }

                private static boolean containsTokenIgnoreCase(byte[] buf, int start, int end, byte[] lowerTok) {
                    int tLen = lowerTok.length;
                    int i = start;
                    while (i < end) {
                        while (i < end && (buf[i] == ' ' || buf[i] == '\\t' || buf[i] == ',')) i++;
                        int tokStart = i;
                        while (i < end && buf[i] != ',' && buf[i] != ' ' && buf[i] != '\\t') i++;
                        if (i - tokStart == tLen && asciiEqIgnoreCase(buf, tokStart, lowerTok)) return true;
                    }
                    return false;
                }

                private static long parseDigits(byte[] buf, int start, int end) {
                    if (start >= end || end - start > 18) return -1L;
                    long v = 0;
                    for (int i = start; i < end; i++) {
                        int d = buf[i] - '0';
                        if (d < 0 || d > 9) return -1L;
                        v = v * 10 + d;
                    }
                    return v;
                }

                private static int writeIntAscii(byte[] out, int p, int val) {
                    if (val < 10) {
                        out[p] = (byte) ('0' + val);
                        return p + 1;
                    }
                    int digits = 0;
                    int tmp = val;
                    while (tmp > 0) {
                        tmp /= 10;
                        digits++;
                    }
                    int end = p + digits;
                    int cur = end;
                    tmp = val;
                    while (tmp > 0) {
                        out[--cur] = (byte) ('0' + (tmp % 10));
                        tmp /= 10;
                    }
                    return end;
                }

                private static int writeStatusLine(byte[] out, int p, int status) {
                    String phrase = switch (status) {
                        case 200 -> "OK";
                        case 201 -> "Created";
                        case 202 -> "Accepted";
                        case 204 -> "No Content";
                        case 205 -> "Reset Content";
                        case 301 -> "Moved Permanently";
                        case 302 -> "Found";
                        case 304 -> "Not Modified";
                        case 400 -> "Bad Request";
                        case 401 -> "Unauthorized";
                        case 403 -> "Forbidden";
                        case 404 -> "Not Found";
                        case 405 -> "Method Not Allowed";
                        case 409 -> "Conflict";
                        case 413 -> "Payload Too Large";
                        case 415 -> "Unsupported Media Type";
                        case 429 -> "Too Many Requests";
                        case 500 -> "Internal Server Error";
                        case 502 -> "Bad Gateway";
                        case 503 -> "Service Unavailable";
                        default -> "Status";
                    };
                    out[p++] = 'H'; out[p++] = 'T'; out[p++] = 'T'; out[p++] = 'P';
                    out[p++] = '/'; out[p++] = '1'; out[p++] = '.'; out[p++] = '1'; out[p++] = ' ';
                    p = writeIntAscii(out, p, status);
                    out[p++] = ' ';
                    for (int i = 0; i < phrase.length(); i++) out[p++] = (byte) phrase.charAt(i);
                    out[p++] = '\\r';
                    out[p++] = '\\n';
                    return p;
                }

                private static class FastHttpServer extends HttpServer {
                    private static final int MAX_PLATFORM_WORKERS = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
                    private final AtomicInteger platformWorkers = new AtomicInteger();
                    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
                    private final Map<String, FastContext> contexts = new ConcurrentHashMap<>();
                    protected ServerSocket serverSocket;
                    private volatile Executor executor;
                    private volatile boolean started;
                    volatile boolean stopped;
                    private volatile SERVER_TYPE directOwner;
                    private volatile FastContext rootDirectContext;
                    private volatile boolean extraContexts;

                    FastHttpServer(InetSocketAddress addr, int backlog) throws IOException {
                        if (addr != null) {
                            bind(addr, backlog);
                        }
                    }

                    boolean tryAttachDirect(SERVER_TYPE owner) {
                        if (directOwner == null && contexts.isEmpty()) {
                            directOwner = owner;
                            return true;
                        }
                        return false;
                    }

                    void registerDirectRoot(HttpHandler fallbackHandler) {
                        var ctx = new FastContext(this, "/", fallbackHandler);
                        rootDirectContext = ctx;
                        contexts.put("/", ctx);
                    }

                    boolean isPureDirect() {
                        FastContext root = rootDirectContext;
                        return !extraContexts && root != null
                                && root.filters.isEmpty()
                                && root.authenticator == null;
                    }

                    protected Socket wrapAcceptedSocket(Socket s) throws IOException {
                        return s;
                    }

                    @Override
                    public synchronized void bind(InetSocketAddress addr, int backlog) throws IOException {
                        Objects.requireNonNull(addr, "addr");
                        if (serverSocket != null && serverSocket.isBound()) {
                            throw new IOException("Server already bound");
                        }
                        ServerSocket ss = new ServerSocket();
                        ss.setReuseAddress(true);
                        ss.bind(addr, backlog);
                        this.serverSocket = ss;
                    }

                    @Override
                    public synchronized void start() {
                        if (serverSocket == null || !serverSocket.isBound()) {
                            throw new IllegalStateException("Server is not bound");
                        }
                        if (started) return;
                        started = true;
                        stopped = false;
                        Thread.ofPlatform().daemon().name("FastHttpServer-Acceptor").start(this::acceptLoop);
                    }

                    private void acceptLoop() {
                        while (!stopped) {
                            Socket socket;
                            try {
                                socket = serverSocket.accept();
                            } catch (IOException e) {
                                if (stopped) return;
                                continue;
                            }
                            openSockets.add(socket);
                            Executor ex = this.executor;
                            if (ex != null) {
                                ex.execute(() -> runConnection(socket));
                            } else if (platformWorkers.incrementAndGet() <= MAX_PLATFORM_WORKERS) {
                                Thread.ofPlatform().daemon().start(() -> {
                                    try {
                                        runConnection(socket);
                                    } finally {
                                        platformWorkers.decrementAndGet();
                                    }
                                });
                            } else {
                                platformWorkers.decrementAndGet();
                                Thread.ofVirtual().start(() -> runConnection(socket));
                            }
                        }
                    }

                    private void runConnection(Socket rawSocket) {
                        try {
                            rawSocket.setTcpNoDelay(true);
                            Socket socket = wrapAcceptedSocket(rawSocket);
                            new Conn().serve(socket, directOwner, this);
                        } catch (IOException ignored) {
                            try { rawSocket.close(); } catch (IOException ignored2) { }
                        } finally {
                            openSockets.remove(rawSocket);
                        }
                    }

                    void dispatchFallback(Conn conn, Socket socket) throws IOException {
                        String path = new String(conn.buf, conn.pathStart, conn.pathEnd - conn.pathStart, ISO_8859_1);
                        FastContext best = null;
                        int bestLen = -1;
                        for (var entry : contexts.entrySet()) {
                            String prefix = entry.getKey();
                            if (path.startsWith(prefix) && prefix.length() > bestLen) {
                                best = entry.getValue();
                                bestLen = prefix.length();
                            }
                        }
                        if (best == null || best.handler == null) {
                            conn.sendStatusEmpty(404);
                            return;
                        }
                        var ex = new FastExchange(conn, best, socket);
                        var allFilters = new ArrayList<Filter>(best.filters);
                        if (best.authenticator != null) {
                            Authenticator.Result res = best.authenticator.authenticate(ex);
                            if (res instanceof Authenticator.Success succ) {
                                ex.principal = succ.getPrincipal();
                            } else if (res instanceof Authenticator.Retry retry) {
                                ex.sendResponseHeaders(retry.getResponseCode(), -1);
                                ex.close();
                                return;
                            } else if (res instanceof Authenticator.Failure fail) {
                                ex.sendResponseHeaders(fail.getResponseCode(), -1);
                                ex.close();
                                return;
                            }
                        }
                        if (allFilters.isEmpty()) {
                            best.handler.handle(ex);
                        } else {
                            new Filter.Chain(allFilters, best.handler).doFilter(ex);
                        }
                        ex.close();
                    }

                    @Override
                    public void setExecutor(Executor executor) {
                        this.executor = executor;
                    }

                    @Override
                    public Executor getExecutor() {
                        return executor;
                    }

                    @Override
                    public synchronized void stop(int delay) {
                        if (delay < 0) throw new IllegalArgumentException("Negative delay");
                        stopped = true;
                        ServerSocket ss = this.serverSocket;
                        if (ss != null) {
                            try { ss.close(); } catch (IOException ignored) { }
                        }
                        for (Socket s : openSockets) {
                            try { s.close(); } catch (IOException ignored) { }
                        }
                        openSockets.clear();
                    }

                    @Override
                    public HttpContext createContext(String path, HttpHandler handler) {
                        Objects.requireNonNull(path, "path");
                        Objects.requireNonNull(handler, "handler");
                        if (!path.startsWith("/")) throw new IllegalArgumentException("Path must start with /");
                        var ctx = new FastContext(this, path, handler);
                        if (contexts.putIfAbsent(path, ctx) != null) {
                            throw new IllegalArgumentException("Context already exists: " + path);
                        }
                        extraContexts = true;
                        return ctx;
                    }

                    @Override
                    public HttpContext createContext(String path) {
                        Objects.requireNonNull(path, "path");
                        if (!path.startsWith("/")) throw new IllegalArgumentException("Path must start with /");
                        var ctx = new FastContext(this, path, null);
                        if (contexts.putIfAbsent(path, ctx) != null) {
                            throw new IllegalArgumentException("Context already exists: " + path);
                        }
                        extraContexts = true;
                        return ctx;
                    }

                    @Override
                    public void removeContext(String path) throws IllegalArgumentException {
                        Objects.requireNonNull(path, "path");
                        if (contexts.remove(path) == null) {
                            throw new IllegalArgumentException("No context for path: " + path);
                        }
                    }

                    @Override
                    public void removeContext(HttpContext context) throws IllegalArgumentException {
                        Objects.requireNonNull(context, "context");
                        if (!contexts.remove(context.getPath(), context)) {
                            throw new IllegalArgumentException("Context not registered");
                        }
                    }

                    @Override
                    public InetSocketAddress getAddress() {
                        ServerSocket ss = this.serverSocket;
                        return ss == null ? null : (InetSocketAddress) ss.getLocalSocketAddress();
                    }
                }

                private static final class FastHttpsServer extends HttpsServer {
                    private final FastHttpServer delegate;
                    private volatile HttpsConfigurator configurator;

                    FastHttpsServer(InetSocketAddress addr, int backlog) throws IOException {
                        this.delegate = new FastHttpServer(addr, backlog) {
                            @Override
                            protected Socket wrapAcceptedSocket(Socket s) throws IOException {
                                HttpsConfigurator cfg = configurator;
                                if (cfg == null) throw new IOException("HttpsConfigurator not set");
                                SSLContext ssl = cfg.getSSLContext();
                                SSLSocket sslSocket = (SSLSocket) ssl.getSocketFactory().createSocket(
                                        s, s.getInetAddress().getHostAddress(), s.getPort(), true);
                                HttpsParametersImpl params = new HttpsParametersImpl(
                                        (InetSocketAddress) s.getRemoteSocketAddress(), cfg);
                                params.setSSLParameters(ssl.getDefaultSSLParameters());
                                cfg.configure(params);
                                SSLParameters sp = params.getSSLParameters();
                                if (sp != null) sslSocket.setSSLParameters(sp);
                                sslSocket.setUseClientMode(false);
                                return sslSocket;
                            }
                        };
                    }

                    @Override public void setHttpsConfigurator(HttpsConfigurator config) {
                        this.configurator = Objects.requireNonNull(config);
                    }
                    @Override public HttpsConfigurator getHttpsConfigurator() { return configurator; }
                    @Override public void bind(InetSocketAddress addr, int backlog) throws IOException { delegate.bind(addr, backlog); }
                    @Override public void start() { delegate.start(); }
                    @Override public void setExecutor(Executor executor) { delegate.setExecutor(executor); }
                    @Override public Executor getExecutor() { return delegate.getExecutor(); }
                    @Override public void stop(int delay) { delegate.stop(delay); }
                    @Override public HttpContext createContext(String path, HttpHandler handler) { return delegate.createContext(path, handler); }
                    @Override public HttpContext createContext(String path) { return delegate.createContext(path); }
                    @Override public void removeContext(String path) { delegate.removeContext(path); }
                    @Override public void removeContext(HttpContext context) { delegate.removeContext(context); }
                    @Override public InetSocketAddress getAddress() { return delegate.getAddress(); }
                }

                private static final class HttpsParametersImpl extends HttpsParameters {
                    private final InetSocketAddress addr;
                    private final HttpsConfigurator cfg;
                    private SSLParameters sslParams;

                    HttpsParametersImpl(InetSocketAddress addr, HttpsConfigurator cfg) {
                        this.addr = addr;
                        this.cfg = cfg;
                    }

                    @Override public InetSocketAddress getClientAddress() { return addr; }
                    @Override public HttpsConfigurator getHttpsConfigurator() { return cfg; }
                    @Override public void setSSLParameters(SSLParameters params) { this.sslParams = params; }
                    SSLParameters getSSLParameters() { return sslParams; }
                }

                private static final class FastContext extends HttpContext {
                    private final FastHttpServer server;
                    private final String path;
                    volatile HttpHandler handler;
                    private final Map<String, Object> attributes = new ConcurrentHashMap<>();
                    final List<Filter> filters = Collections.synchronizedList(new ArrayList<>());
                    volatile Authenticator authenticator;

                    FastContext(FastHttpServer server, String path, HttpHandler handler) {
                        this.server = server;
                        this.path = path;
                        this.handler = handler;
                    }

                    @Override public HttpHandler getHandler() { return handler; }
                    @Override public void setHandler(HttpHandler h) { this.handler = Objects.requireNonNull(h); }
                    @Override public String getPath() { return path; }
                    @Override public HttpServer getServer() { return server; }
                    @Override public Map<String, Object> getAttributes() { return attributes; }
                    @Override public List<Filter> getFilters() { return filters; }
                    @Override public Authenticator setAuthenticator(Authenticator auth) {
                        Authenticator prev = this.authenticator;
                        this.authenticator = auth;
                        return prev;
                    }
                    @Override public Authenticator getAuthenticator() { return authenticator; }
                }

                private static final class FastExchange extends HttpExchange {
                    private final Conn conn;
                    private final FastContext ctx;
                    private final Socket socket;
                    private final Headers reqHeaders;
                    private final Headers rspHeaders = new Headers();
                    private final URI uri;
                    private final String method;
                    private InputStream reqStream;
                    private OutputStream rspStream;
                    private final ByteArrayOutputStream rspBuffer = new ByteArrayOutputStream(256);
                    private final Map<String, Object> attrs = new ConcurrentHashMap<>();
                    private int rcode = -1;
                    private boolean emptyResp;
                    private boolean closed;
                    HttpPrincipal principal;

                    FastExchange(Conn conn, FastContext ctx, Socket socket) {
                        this.conn = conn;
                        this.ctx = ctx;
                        this.socket = socket;
                        this.reqHeaders = conn.toRequestHeaders();
                        this.uri = conn.toRequestUri();
                        this.method = conn.methodString();
                    }

                    @Override public Headers getRequestHeaders() { return reqHeaders; }
                    @Override public Headers getResponseHeaders() { return rspHeaders; }
                    @Override public URI getRequestURI() { return uri; }
                    @Override public String getRequestMethod() { return method; }
                    @Override public HttpContext getHttpContext() { return ctx; }

                    @Override
                    public InputStream getRequestBody() {
                        if (reqStream == null) {
                            try {
                                reqStream = new ByteArrayInputStream(conn.readAllBodyBytes());
                            } catch (IOException e) {
                                reqStream = InputStream.nullInputStream();
                            }
                        }
                        return reqStream;
                    }

                    @Override
                    public OutputStream getResponseBody() {
                        return rspStream != null ? rspStream : rspBuffer;
                    }

                    @Override
                    public void sendResponseHeaders(int rCode, long responseLength) throws IOException {
                        this.rcode = rCode;
                        this.emptyResp = (responseLength < 0);
                    }

                    @Override
                    public void close() {
                        if (closed) return;
                        closed = true;
                        if (rcode > 0) {
                            try {
                                byte[] b = rspBuffer.toByteArray();
                                conn.writeFallbackExchange(rcode, rspHeaders, b, b.length, emptyResp);
                            } catch (IOException ignored) {
                            }
                        }
                    }

                    @Override public InetSocketAddress getRemoteAddress() {
                        return (InetSocketAddress) socket.getRemoteSocketAddress();
                    }
                    @Override public int getResponseCode() { return rcode; }
                    @Override public InetSocketAddress getLocalAddress() {
                        return (InetSocketAddress) socket.getLocalSocketAddress();
                    }
                    @Override public String getProtocol() { return "HTTP/1.1"; }
                    @Override public Object getAttribute(String name) { return attrs.get(name); }
                    @Override public void setAttribute(String name, Object value) {
                        if (value == null) attrs.remove(name);
                        else attrs.put(name, value);
                    }
                    @Override public void setStreams(InputStream i, OutputStream o) {
                        if (i != null) this.reqStream = i;
                        if (o != null) this.rspStream = o;
                    }
                    @Override public HttpPrincipal getPrincipal() { return principal; }
                }
            """;
