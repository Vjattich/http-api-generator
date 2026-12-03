package benchmarks.jmh;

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

public final class TelegramBotApi {
    public TelegramBotApi(Map<String, String> variables) {
        this(HttpClient.newHttpClient(), Map.copyOf(variables));
    }

    public TelegramBotApi(HttpClient client, Map<String, String> variables) {
        this.client = Objects.requireNonNull(client);
        this.variables = Map.copyOf(variables);
        this.getUpdatesUri = URI.create("https://api.telegram.org/bot" + encode(variable("botToken")).replace("+", "%20") + "/getUpdates");
        this.sendMessageUri = URI.create("https://api.telegram.org/bot" + encode(variable("botToken")).replace("+", "%20") + "/sendMessage");
        this.editMessageTextUri = URI.create("https://api.telegram.org/bot" + encode(variable("botToken")).replace("+", "%20") + "/editMessageText");
        this.answerCallbackQueryUri = URI.create("https://api.telegram.org/bot" + encode(variable("botToken")).replace("+", "%20") + "/answerCallbackQuery");
        this.deleteMessageUri = URI.create("https://api.telegram.org/bot" + encode(variable("botToken")).replace("+", "%20") + "/deleteMessage");
    }

    public record GetUpdatesRequest(String updateOffset, String messageTimeout, String allowedUpdates) {}

    public record GetUpdatesResponse(Boolean ok, List<Result> result) {
        public record Result(Long updateId, Message message, CallbackQuery callbackQuery) {}
        public record CallbackQuery(String id, Message message, String data) {}
    }

    public GetUpdatesResponse getUpdates(GetUpdatesRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return getUpdates(arguments.updateOffset(), arguments.messageTimeout(), arguments.allowedUpdates());
    }

    public CompletableFuture<GetUpdatesResponse> getUpdatesAsync(GetUpdatesRequest arguments) {
        Objects.requireNonNull(arguments);
        return getUpdatesAsync(arguments.updateOffset(), arguments.messageTimeout(), arguments.allowedUpdates());
    }

    public record SendMessageRequest(String chatId, String text, String replyMarkup) {}

    public record SendMessageResponse(Boolean ok, Message result) {}

    public SendMessageResponse sendMessage(SendMessageRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return sendMessage(arguments.chatId(), arguments.text(), arguments.replyMarkup());
    }

    public CompletableFuture<SendMessageResponse> sendMessageAsync(SendMessageRequest arguments) {
        Objects.requireNonNull(arguments);
        return sendMessageAsync(arguments.chatId(), arguments.text(), arguments.replyMarkup());
    }

    public record EditMessageTextRequest(String chatId, String messageId, String text, String replyMarkup) {}

    public record EditMessageTextResponse(Boolean ok, Message result) {}

    public EditMessageTextResponse editMessageText(EditMessageTextRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return editMessageText(arguments.chatId(), arguments.messageId(), arguments.text(), arguments.replyMarkup());
    }

    public CompletableFuture<EditMessageTextResponse> editMessageTextAsync(EditMessageTextRequest arguments) {
        Objects.requireNonNull(arguments);
        return editMessageTextAsync(arguments.chatId(), arguments.messageId(), arguments.text(), arguments.replyMarkup());
    }

    public record AnswerCallbackQueryRequest(String callbackQueryId) {}

    public record AnswerCallbackQueryResponse(Boolean ok, Boolean result) {}

    public AnswerCallbackQueryResponse answerCallbackQuery(AnswerCallbackQueryRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return answerCallbackQuery(arguments.callbackQueryId());
    }

    public CompletableFuture<AnswerCallbackQueryResponse> answerCallbackQueryAsync(AnswerCallbackQueryRequest arguments) {
        Objects.requireNonNull(arguments);
        return answerCallbackQueryAsync(arguments.callbackQueryId());
    }

    public record DeleteMessageRequest(String chatId, String messageId) {}

    public record DeleteMessageResponse(Boolean ok, Boolean result) {}

    public DeleteMessageResponse deleteMessage(DeleteMessageRequest arguments) throws IOException, InterruptedException {
        Objects.requireNonNull(arguments);
        return deleteMessage(arguments.chatId(), arguments.messageId());
    }

    public CompletableFuture<DeleteMessageResponse> deleteMessageAsync(DeleteMessageRequest arguments) {
        Objects.requireNonNull(arguments);
        return deleteMessageAsync(arguments.chatId(), arguments.messageId());
    }

    public record Message(Long messageId, Chat chat, String text) {}

    public record Chat(Long id) {}

    // Internal implementation

    private final HttpClient client;
    private final Map<String, String> variables;

    private static final HttpHeaders GET_UPDATES_HEADERS = headersOf("Content-Type", "application/x-www-form-urlencoded");

    private final URI getUpdatesUri;

    private final URI sendMessageUri;

    private final URI editMessageTextUri;

    private final URI answerCallbackQueryUri;

    private final URI deleteMessageUri;

    private GetUpdatesResponse getUpdates(String updateOffset, String messageTimeout, String allowedUpdates) throws IOException, InterruptedException {
        return _parseGetUpdates(client.send(_buildGetUpdates(updateOffset, messageTimeout, allowedUpdates), GetUpdatesResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<GetUpdatesResponse> getUpdatesAsync(String updateOffset, String messageTimeout, String allowedUpdates) {
        return client.sendAsync(_buildGetUpdates(updateOffset, messageTimeout, allowedUpdates), GetUpdatesResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseGetUpdates(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildGetUpdates(String updateOffset, String messageTimeout, String allowedUpdates) {
        FormBuffer _form = new FormBuffer(34 + (updateOffset != null ? updateOffset.length() << 1 : 0) + (messageTimeout != null ? messageTimeout.length() << 1 : 0) + (allowedUpdates != null ? allowedUpdates.length() << 1 : 0));
        if (updateOffset != null) {
            _form.appendAscii("offset=");
            _form.appendValue(updateOffset);
        }
        if (messageTimeout != null) {
            _form.appendAscii(_form.length() == 0 ? "timeout=" : "&timeout=");
            _form.appendValue(messageTimeout);
        }
        if (allowedUpdates != null) {
            _form.appendAscii(_form.length() == 0 ? "allowed_updates=" : "&allowed_updates=");
            _form.appendValue(allowedUpdates);
        }
        return new FastRequest(getUpdatesUri, "POST", GET_UPDATES_HEADERS, _form.toPublisher());
    }

    private static GetUpdatesResponse _parseGetUpdates(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof GetUpdatesResponse _r) return _r;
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
            var _result = GetUpdatesResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private SendMessageResponse sendMessage(String chatId, String text, String replyMarkup) throws IOException, InterruptedException {
        return _parseSendMessage(client.send(_buildSendMessage(chatId, text, replyMarkup), SendMessageResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<SendMessageResponse> sendMessageAsync(String chatId, String text, String replyMarkup) {
        return client.sendAsync(_buildSendMessage(chatId, text, replyMarkup), SendMessageResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseSendMessage(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildSendMessage(String chatId, String text, String replyMarkup) {
        FormBuffer _form = new FormBuffer(29 + (chatId != null ? chatId.length() << 1 : 0) + (text != null ? text.length() << 1 : 0) + (replyMarkup != null ? replyMarkup.length() << 1 : 0));
        if (chatId != null) {
            _form.appendAscii("chat_id=");
            _form.appendValue(chatId);
        }
        if (text != null) {
            _form.appendAscii(_form.length() == 0 ? "text=" : "&text=");
            _form.appendValue(text);
        }
        if (replyMarkup != null) {
            _form.appendAscii(_form.length() == 0 ? "reply_markup=" : "&reply_markup=");
            _form.appendValue(replyMarkup);
        }
        return new FastRequest(sendMessageUri, "POST", GET_UPDATES_HEADERS, _form.toPublisher());
    }

    private static SendMessageResponse _parseSendMessage(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof SendMessageResponse _r) return _r;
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
            var _result = SendMessageResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private EditMessageTextResponse editMessageText(String chatId, String messageId, String text, String replyMarkup) throws IOException, InterruptedException {
        return _parseEditMessageText(client.send(_buildEditMessageText(chatId, messageId, text, replyMarkup), EditMessageTextResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<EditMessageTextResponse> editMessageTextAsync(String chatId, String messageId, String text, String replyMarkup) {
        return client.sendAsync(_buildEditMessageText(chatId, messageId, text, replyMarkup), EditMessageTextResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseEditMessageText(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildEditMessageText(String chatId, String messageId, String text, String replyMarkup) {
        FormBuffer _form = new FormBuffer(57 + (chatId != null ? chatId.length() << 1 : 0) + (messageId != null ? messageId.length() << 1 : 0) + (text != null ? text.length() << 1 : 0) + (replyMarkup != null ? replyMarkup.length() << 1 : 0));
        if (chatId != null) {
            _form.appendAscii("chat_id=");
            _form.appendValue(chatId);
        }
        if (messageId != null) {
            _form.appendAscii(_form.length() == 0 ? "message_id=" : "&message_id=");
            _form.appendValue(messageId);
        }
        if (text != null) {
            _form.appendAscii(_form.length() == 0 ? "text=" : "&text=");
            _form.appendValue(text);
        }
        _form.appendAscii(_form.length() == 0 ? "parse_mode=HTML" : "&parse_mode=HTML");
        if (replyMarkup != null) {
            _form.appendAscii("&reply_markup=");
            _form.appendValue(replyMarkup);
        }
        return new FastRequest(editMessageTextUri, "POST", GET_UPDATES_HEADERS, _form.toPublisher());
    }

    private static EditMessageTextResponse _parseEditMessageText(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof EditMessageTextResponse _r) return _r;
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
            var _result = EditMessageTextResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private AnswerCallbackQueryResponse answerCallbackQuery(String callbackQueryId) throws IOException, InterruptedException {
        return _parseAnswerCallbackQuery(client.send(_buildAnswerCallbackQuery(callbackQueryId), AnswerCallbackQueryResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<AnswerCallbackQueryResponse> answerCallbackQueryAsync(String callbackQueryId) {
        return client.sendAsync(_buildAnswerCallbackQuery(callbackQueryId), AnswerCallbackQueryResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseAnswerCallbackQuery(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildAnswerCallbackQuery(String callbackQueryId) {
        FormBuffer _form = new FormBuffer(19 + (callbackQueryId != null ? callbackQueryId.length() << 1 : 0));
        if (callbackQueryId != null) {
            _form.appendAscii("callback_query_id=");
            _form.appendValue(callbackQueryId);
        }
        return new FastRequest(answerCallbackQueryUri, "POST", GET_UPDATES_HEADERS, _form.toPublisher());
    }

    private static AnswerCallbackQueryResponse _parseAnswerCallbackQuery(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof AnswerCallbackQueryResponse _r) return _r;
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
            var _result = AnswerCallbackQueryResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private DeleteMessageResponse deleteMessage(String chatId, String messageId) throws IOException, InterruptedException {
        return _parseDeleteMessage(client.send(_buildDeleteMessage(chatId, messageId), DeleteMessageResponseCodec.BODY_HANDLER));
    }

    private CompletableFuture<DeleteMessageResponse> deleteMessageAsync(String chatId, String messageId) {
        return client.sendAsync(_buildDeleteMessage(chatId, messageId), DeleteMessageResponseCodec.BODY_HANDLER)
                .thenApply(_res -> {
                    try {
                        return _parseDeleteMessage(_res);
                    } catch (IOException e) {
                        throw new CompletionException(e);
                    }
                });
    }

    private HttpRequest _buildDeleteMessage(String chatId, String messageId) {
        FormBuffer _form = new FormBuffer(21 + (chatId != null ? chatId.length() << 1 : 0) + (messageId != null ? messageId.length() << 1 : 0));
        if (chatId != null) {
            _form.appendAscii("chat_id=");
            _form.appendValue(chatId);
        }
        if (messageId != null) {
            _form.appendAscii(_form.length() == 0 ? "message_id=" : "&message_id=");
            _form.appendValue(messageId);
        }
        return new FastRequest(deleteMessageUri, "POST", GET_UPDATES_HEADERS, _form.toPublisher());
    }

    private static DeleteMessageResponse _parseDeleteMessage(HttpResponse<Object> _res) throws IOException {
        if (_res.statusCode() < 200 || _res.statusCode() >= 300) {
            throw new IOException("HTTP " + _res.statusCode());
        }
        Object _body = _res.body();
        if (_body instanceof DeleteMessageResponse _r) return _r;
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
            var _result = DeleteMessageResponseCodec.readJson(_json);
            _json.finish();
            return _result;
        } catch (IllegalArgumentException | ArithmeticException e) {
            throw new IOException("Invalid JSON response", e);
        }
    }

    private static final class GetUpdatesResponseCodec {
        private static final byte[] KEY_0 = "\"ok\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"result\":".getBytes(StandardCharsets.US_ASCII);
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
        private static GetUpdatesResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static GetUpdatesResponse readJsonBody(ResponseJson json) {
            Boolean field0 = null;
            List<GetUpdatesResponse.Result> field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableBool();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = readList0(json);
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new GetUpdatesResponse(field0, field1);
        }
        private static GetUpdatesResponse readJsonUnordered(ResponseJson json, Boolean field0, List<GetUpdatesResponse.Result> field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3548 -> {
                        if (json.keyEqualsToken(KEY_0, "ok")) {
                            field0 = json.nullableBool();
                            continue;
                        }
                    }
                    case -934426595 -> {
                        if (json.keyEqualsToken(KEY_1, "result")) {
                            field1 = readList0(json);
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new GetUpdatesResponse(field0, field1);
        }
        private static List<GetUpdatesResponse.Result> readList0(ResponseJson json) {
            if (!json.take('[')) return json.<List<GetUpdatesResponse.Result>>expectNull();
            if (json.take(']')) return List.of();
            int firstStart = json.position;
            GetUpdatesResponse.Result first = json.take('{') ? GetUpdatesResponseResultCodec.readJsonBody(json) : json.<GetUpdatesResponse.Result>expectNull();
            if (!json.more(']')) return Collections.singletonList(first);
            int itemBytes = Math.max(2, json.position - firstStart);
            int est = Math.min(512, Math.max(4, (json.remaining() / itemBytes) + 4));
            var list = new ArrayList<GetUpdatesResponse.Result>(est);
            list.add(first);
            do {
                list.add(json.take('{') ? GetUpdatesResponseResultCodec.readJsonBody(json) : json.<GetUpdatesResponse.Result>expectNull());
            } while (json.more(']'));
            return list;
        }
    }

    private static final class GetUpdatesResponseResultCodec {
        private static final byte[] KEY_0 = "\"update_id\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"message\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_2 = "\"callback_query\":".getBytes(StandardCharsets.US_ASCII);
        private static GetUpdatesResponse.Result readJsonBody(ResponseJson json) {
            Long field0 = null;
            Message field1 = null;
            GetUpdatesResponse.CallbackQuery field2 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableLong();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_2)) {
                    field2 = json.take('{') ? GetUpdatesResponseCallbackQueryCodec.readJsonBody(json) : json.<GetUpdatesResponse.CallbackQuery>expectNull();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1, field2);
            }
            return new GetUpdatesResponse.Result(field0, field1, field2);
        }
        private static GetUpdatesResponse.Result readJsonUnordered(ResponseJson json, Long field0, Message field1, GetUpdatesResponse.CallbackQuery field2) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case -1949198255 -> {
                        if (json.keyEqualsToken(KEY_0, "update_id")) {
                            field0 = json.nullableLong();
                            continue;
                        }
                    }
                    case 954925063 -> {
                        if (json.keyEqualsToken(KEY_1, "message")) {
                            field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                            continue;
                        }
                    }
                    case 1790809166 -> {
                        if (json.keyEqualsToken(KEY_2, "callback_query")) {
                            field2 = json.take('{') ? GetUpdatesResponseCallbackQueryCodec.readJsonBody(json) : json.<GetUpdatesResponse.CallbackQuery>expectNull();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new GetUpdatesResponse.Result(field0, field1, field2);
        }
    }

    private static final class GetUpdatesResponseCallbackQueryCodec {
        private static final byte[] KEY_0 = "\"id\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"message\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_2 = "\"data\":".getBytes(StandardCharsets.US_ASCII);
        private static GetUpdatesResponse.CallbackQuery readJsonBody(ResponseJson json) {
            String field0 = null;
            Message field1 = null;
            String field2 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableString();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_2)) {
                    field2 = json.nullableString();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1, field2);
            }
            return new GetUpdatesResponse.CallbackQuery(field0, field1, field2);
        }
        private static GetUpdatesResponse.CallbackQuery readJsonUnordered(ResponseJson json, String field0, Message field1, String field2) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3355 -> {
                        if (json.keyEqualsToken(KEY_0, "id")) {
                            field0 = json.nullableString();
                            continue;
                        }
                    }
                    case 954925063 -> {
                        if (json.keyEqualsToken(KEY_1, "message")) {
                            field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                            continue;
                        }
                    }
                    case 3076010 -> {
                        if (json.keyEqualsToken(KEY_2, "data")) {
                            field2 = json.nullableString();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new GetUpdatesResponse.CallbackQuery(field0, field1, field2);
        }
    }

    private static final class SendMessageResponseCodec {
        private static final byte[] KEY_0 = "\"ok\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"result\":".getBytes(StandardCharsets.US_ASCII);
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
        private static SendMessageResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static SendMessageResponse readJsonBody(ResponseJson json) {
            Boolean field0 = null;
            Message field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableBool();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new SendMessageResponse(field0, field1);
        }
        private static SendMessageResponse readJsonUnordered(ResponseJson json, Boolean field0, Message field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3548 -> {
                        if (json.keyEqualsToken(KEY_0, "ok")) {
                            field0 = json.nullableBool();
                            continue;
                        }
                    }
                    case -934426595 -> {
                        if (json.keyEqualsToken(KEY_1, "result")) {
                            field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new SendMessageResponse(field0, field1);
        }
    }

    private static final class EditMessageTextResponseCodec {
        private static final byte[] KEY_0 = "\"ok\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"result\":".getBytes(StandardCharsets.US_ASCII);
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
        private static EditMessageTextResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static EditMessageTextResponse readJsonBody(ResponseJson json) {
            Boolean field0 = null;
            Message field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableBool();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new EditMessageTextResponse(field0, field1);
        }
        private static EditMessageTextResponse readJsonUnordered(ResponseJson json, Boolean field0, Message field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3548 -> {
                        if (json.keyEqualsToken(KEY_0, "ok")) {
                            field0 = json.nullableBool();
                            continue;
                        }
                    }
                    case -934426595 -> {
                        if (json.keyEqualsToken(KEY_1, "result")) {
                            field1 = json.take('{') ? MessageCodec.readJsonBody(json) : json.<Message>expectNull();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new EditMessageTextResponse(field0, field1);
        }
    }

    private static final class AnswerCallbackQueryResponseCodec {
        private static final byte[] KEY_0 = "\"ok\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"result\":".getBytes(StandardCharsets.US_ASCII);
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
        private static AnswerCallbackQueryResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static AnswerCallbackQueryResponse readJsonBody(ResponseJson json) {
            Boolean field0 = null;
            Boolean field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableBool();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.nullableBool();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new AnswerCallbackQueryResponse(field0, field1);
        }
        private static AnswerCallbackQueryResponse readJsonUnordered(ResponseJson json, Boolean field0, Boolean field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3548 -> {
                        if (json.keyEqualsToken(KEY_0, "ok")) {
                            field0 = json.nullableBool();
                            continue;
                        }
                    }
                    case -934426595 -> {
                        if (json.keyEqualsToken(KEY_1, "result")) {
                            field1 = json.nullableBool();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new AnswerCallbackQueryResponse(field0, field1);
        }
    }

    private static final class DeleteMessageResponseCodec {
        private static final byte[] KEY_0 = "\"ok\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"result\":".getBytes(StandardCharsets.US_ASCII);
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
        private static DeleteMessageResponse readJson(ResponseJson json) {
            json.expect('{');
            return readJsonBody(json);
        }
        private static DeleteMessageResponse readJsonBody(ResponseJson json) {
            Boolean field0 = null;
            Boolean field1 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableBool();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.nullableBool();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1);
            }
            return new DeleteMessageResponse(field0, field1);
        }
        private static DeleteMessageResponse readJsonUnordered(ResponseJson json, Boolean field0, Boolean field1) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3548 -> {
                        if (json.keyEqualsToken(KEY_0, "ok")) {
                            field0 = json.nullableBool();
                            continue;
                        }
                    }
                    case -934426595 -> {
                        if (json.keyEqualsToken(KEY_1, "result")) {
                            field1 = json.nullableBool();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new DeleteMessageResponse(field0, field1);
        }
    }

    private static final class MessageCodec {
        private static final byte[] KEY_0 = "\"message_id\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_1 = "\"chat\":".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] KEY_2 = "\"text\":".getBytes(StandardCharsets.US_ASCII);
        private static Message readJsonBody(ResponseJson json) {
            Long field0 = null;
            Chat field1 = null;
            String field2 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableLong();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_1)) {
                    field1 = json.take('{') ? ChatCodec.readJsonBody(json) : json.<Chat>expectNull();
                    more = json.more('}');
                }
                if (more && json.matchKey(KEY_2)) {
                    field2 = json.nullableString();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0, field1, field2);
            }
            return new Message(field0, field1, field2);
        }
        private static Message readJsonUnordered(ResponseJson json, Long field0, Chat field1, String field2) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case -1690722221 -> {
                        if (json.keyEqualsToken(KEY_0, "message_id")) {
                            field0 = json.nullableLong();
                            continue;
                        }
                    }
                    case 3052376 -> {
                        if (json.keyEqualsToken(KEY_1, "chat")) {
                            field1 = json.take('{') ? ChatCodec.readJsonBody(json) : json.<Chat>expectNull();
                            continue;
                        }
                    }
                    case 3556653 -> {
                        if (json.keyEqualsToken(KEY_2, "text")) {
                            field2 = json.nullableString();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new Message(field0, field1, field2);
        }
    }

    private static final class ChatCodec {
        private static final byte[] KEY_0 = "\"id\":".getBytes(StandardCharsets.US_ASCII);
        private static Chat readJsonBody(ResponseJson json) {
            Long field0 = null;
            if (!json.take('}')) {
                boolean more = true;
                if (json.matchKey(KEY_0)) {
                    field0 = json.nullableLong();
                    more = json.more('}');
                }
                if (more) return readJsonUnordered(json, field0);
            }
            return new Chat(field0);
        }
        private static Chat readJsonUnordered(ResponseJson json, Long field0) {
            do {
                int hash = json.nextKeyHash();
                switch (hash) {
                    case 3355 -> {
                        if (json.keyEqualsToken(KEY_0, "id")) {
                            field0 = json.nullableLong();
                            continue;
                        }
                    }
                }
                json.skipValue();
            } while (json.more('}'));
            return new Chat(field0);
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
