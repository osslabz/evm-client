/*
 * Copyright 2020 Web3 Labs Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.web3j.protocol.websocket;

import io.reactivex.BackpressureStrategy;
import io.reactivex.Flowable;
import io.reactivex.subjects.BehaviorSubject;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.web3j.protocol.ObjectMapperFactory;
import org.web3j.protocol.Web3jService;
import org.web3j.protocol.core.BatchRequest;
import org.web3j.protocol.core.BatchResponse;
import org.web3j.protocol.core.Request;
import org.web3j.protocol.core.Response;
import org.web3j.protocol.core.methods.response.EthSubscribe;
import org.web3j.protocol.core.methods.response.EthUnsubscribe;
import org.web3j.protocol.websocket.events.Notification;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Web socket service that allows to interact with JSON-RPC via WebSocket protocol.
 *
 * <p>Allows to interact with JSON-RPC either by sending individual requests or by subscribing to a
 * stream of notifications. To subscribe to a notification it first sends a special JSON-RPC request
 * that returns a unique subscription id. A subscription id is used to identify events for a single
 * notifications stream.
 *
 * <p>To unsubscribe from a stream of notifications it should send another JSON-RPC request.
 */
public class LongLivingWebSocketService implements Web3jService {
    private static final Logger log = LoggerFactory.getLogger(LongLivingWebSocketService.class);

    // Timeout for JSON-RPC requests
    static final long REQUEST_TIMEOUT = 60 * 5;
    // replaced batch's next id
    static final AtomicLong nextBatchId = new AtomicLong(0);

    // WebSocket client
    private final WebSocketClient webSocketClient;
    private boolean shouldReConnect;
    // Executor to schedule request timeouts
    private final ScheduledExecutorService executor;
    // Object mapper to map incoming JSON objects
    private final ObjectMapper objectMapper;
    private final boolean includeRawResponses;

    // Map of a sent request id to objects necessary to process this request
    private Map<Long, WebSocketRequest<?>> requestForId = new ConcurrentHashMap<>();
    // Map of a sent subscription request id to objects necessary to process
    // subscription events
    private Map<Long, WebSocketSubscription<?>> subscriptionRequestForId = new ConcurrentHashMap<>();
    // Map of a subscription id to objects necessary to process incoming events
    private Map<String, WebSocketSubscription<?>> subscriptionForId = new ConcurrentHashMap<>();

    public LongLivingWebSocketService(String serverUrl, boolean includeRawResponses) {
        this(new WebSocketClient(parseURI(serverUrl)), includeRawResponses);
    }

    public LongLivingWebSocketService(WebSocketClient webSocketClient, boolean includeRawResponses) {
        this(webSocketClient, Executors.newScheduledThreadPool(1), includeRawResponses);
    }

    LongLivingWebSocketService(
            WebSocketClient webSocketClient, ScheduledExecutorService executor, boolean includeRawResponses) {
        this.webSocketClient = webSocketClient;
        this.executor = executor;
        this.objectMapper = ObjectMapperFactory.getObjectMapper();
        this.includeRawResponses = includeRawResponses;
        this.webSocketClient.setConnectionLostTimeout(15);
    }

    /**
     * Connect to a WebSocket server.
     *
     * @throws ConnectException thrown if failed to connect to the server via WebSocket protocol
     */
    public void connect() throws ConnectException {
        connect(s -> {}, t -> {}, () -> {});
    }

    public void connect(Consumer<String> onMessage, Consumer<Throwable> onError, Runnable onClose)
            throws ConnectException {
        try {
            connectToWebSocket();
            setWebSocketListener(onMessage, onError, onClose);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while connecting via WebSocket protocol");
        }
    }

    private void connectToWebSocket() throws InterruptedException, ConnectException {
        boolean connected = shouldReConnect ? webSocketClient.reconnectBlocking() : webSocketClient.connectBlocking();

        shouldReConnect = true;
        if (!connected) {
            throw new ConnectException("Failed to connect to WebSocket");
        }
        webSocketClient.setConnectionLostTimeout(15);
    }

    private void setWebSocketListener(Consumer<String> onMessage, Consumer<Throwable> onError, Runnable onClose) {
        webSocketClient.setListener(new WebSocketListener() {
            @Override
            public void onMessage(String message) throws IOException {
                onWebSocketMessage(message);
                onMessage.accept(message);
            }

            @Override
            public void onError(Exception e) {
                log.error("Received error from a WebSocket connection", e);
                onError.accept(e);
            }

            @Override
            public void onClose() {
                onWebSocketClose();
                onClose.run();
            }
        });
    }

    // Unwraps the ExecutionException to rethrow the request's own failure.
    @SuppressWarnings("PMD.PreserveStackTrace")
    @Override
    public <T extends Response> T send(Request request, Class<T> responseType) throws IOException {
        try {
            return sendAsync(request, responseType).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted WebSocket request", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException) {
                throw (IOException) e.getCause();
            }

            throw new RuntimeException("Unexpected exception", e.getCause());
        }
    }

    @Override
    public <T extends Response> CompletableFuture<T> sendAsync(Request request, Class<T> responseType) {

        CompletableFuture<T> result = new CompletableFuture<>();
        long requestId = request.getId();
        requestForId.put(requestId, new WebSocketRequest<>(result, responseType));
        try {
            sendRequest(request, requestId);
        } catch (JacksonException e) {
            closeRequest(requestId, e);
        }

        return result;
    }

    // Unwraps the ExecutionException to rethrow the batch's own failure.
    @SuppressWarnings("PMD.PreserveStackTrace")
    @Override
    public BatchResponse sendBatch(BatchRequest requests) throws IOException {
        try {
            return sendBatchAsync(requests).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted WebSocket batch requests", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException) {
                throw (IOException) e.getCause();
            }

            throw new RuntimeException("Unexpected exception", e.getCause());
        }
    }

    @Override
    public CompletableFuture<BatchResponse> sendBatchAsync(BatchRequest requests) {
        CompletableFuture<BatchResponse> result = new CompletableFuture<>();

        // replace first batch elements's id to handle response
        long requestId = nextBatchId.getAndIncrement();
        Request<?, ? extends Response<?>> firstRequest = requests.getRequests().get(0);
        long originId = firstRequest.getId();
        requests.getRequests().get(0).setId(requestId);

        requestForId.put(requestId, new WebSocketRequests(result, requests.getRequests(), originId));

        try {
            sendBatchRequest(requests, requestId);
        } catch (JacksonException e) {
            closeRequest(requestId, e);
        }

        return result;
    }

    private void sendRequest(Request request, long requestId) throws JacksonException {
        String payload = objectMapper.writeValueAsString(request);
        forceOpenConnection();
        log.debug("Sending request: {}", payload);
        webSocketClient.send(payload);
        setRequestTimeout(requestId);
    }

    private void sendBatchRequest(BatchRequest request, long requestId) throws JacksonException {
        String payload = objectMapper.writeValueAsString(request.getRequests());
        forceOpenConnection();
        log.debug("Sending batch request: {}", payload);
        webSocketClient.send(payload);
        setRequestTimeout(requestId);
    }

    private void forceOpenConnection() {
        if (!webSocketClient.isOpen()) {
            log.warn("Websocket identified as closed during send, trying to reconnect...");
            try {
                boolean reconnected = webSocketClient.reconnectBlocking();
                if (reconnected) {
                    log.info("Websocket successfully reconnected.");
                } else {
                    throw new IllegalStateException("Websocket could not be reconnected, exiting.");
                }
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }

    // The timeout reports through the request's own future; closeRequest skips answered requests.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void setRequestTimeout(long requestId) {
        executor.schedule(
                () -> closeRequest(
                        requestId, new IOException(String.format("Request with id %d timed out", requestId))),
                REQUEST_TIMEOUT,
                TimeUnit.SECONDS);
    }

    void closeRequest(long requestId, Exception e) {
        WebSocketRequest<?> request = requestForId.remove(requestId);
        // The timeout scheduled for every request fires after its reply too.
        if (request != null) {
            request.getOnReply().completeExceptionally(e);
        }
    }

    void onWebSocketMessage(String messageStr) throws IOException {
        JsonNode replyJson = parseToTree(messageStr);

        if (isReply(replyJson)) {
            processRequestReply(messageStr, replyJson);
        } else if (isBatchReply(replyJson)) {
            processBatchRequestReply(messageStr, (ArrayNode) replyJson);
        } else if (isSubscriptionEvent(replyJson)) {
            processSubscriptionEvent(messageStr, replyJson);
        } else {
            throw new IOException("Unknown message type");
        }
    }

    // requestForId mixes response types; each reply is converted to its own request's type.
    @SuppressWarnings("unchecked")
    private void processRequestReply(String replyStr, JsonNode replyJson) throws IOException {
        long replyId = getReplyId(replyJson);
        WebSocketRequest request = getAndRemoveRequest(replyId);
        try {
            Object reply = objectMapper.convertValue(replyJson, request.getResponseType());
            if (includeRawResponses && reply instanceof Response<?> response) {
                response.setRawResponse(replyStr);
            }
            // Instead of sending a reply to a caller asynchronously we need to process it here
            // to avoid race conditions we need to modify state of this class.
            if (reply instanceof EthSubscribe subscribeReply) {
                processSubscriptionResponse(replyId, subscribeReply);
            }

            sendReplyToListener(request, reply);
        } catch (JacksonException e) {
            sendExceptionToListener(replyStr, request, e);
        }
    }

    private void processBatchRequestReply(String replyStr, ArrayNode replyJson) throws IOException {
        long replyId = getReplyId(replyJson.get(0));
        WebSocketRequests webSocketRequests = (WebSocketRequests) getAndRemoveRequest(replyId);
        try {
            // rollback request id of first batch elt
            ((ObjectNode) replyJson.get(0)).put("id", webSocketRequests.getOriginId());

            List<Request<?, ? extends Response<?>>> requests = webSocketRequests.getRequests();
            List<Response<?>> responses = new ArrayList<>(replyJson.size());

            for (int i = 0; i < replyJson.size(); i++) {
                Response<?> response = objectMapper.treeToValue(
                        replyJson.get(i), requests.get(i).getResponseType());
                if (includeRawResponses) {
                    response.setRawResponse(replyJson.get(i).toString());
                }
                responses.add(response);
            }

            sendReplyToListener(webSocketRequests, new BatchResponse(requests, responses));
        } catch (JacksonException e) {
            sendExceptionToListener(replyStr, webSocketRequests, e);
        }
    }

    // subscriptionRequestForId mixes notification types; each entry carries its own subject and type.
    @SuppressWarnings("unchecked")
    private void processSubscriptionResponse(long replyId, EthSubscribe reply) throws IOException {
        WebSocketSubscription subscription = subscriptionRequestForId.get(replyId);
        processSubscriptionResponse(reply, subscription.getSubject(), subscription.getResponseType());
    }

    private <T extends Notification<?>> void processSubscriptionResponse(
            EthSubscribe subscriptionReply, BehaviorSubject<T> subject, Class<T> responseType) {
        if (!subscriptionReply.hasError()) {
            establishSubscription(subject, responseType, subscriptionReply);
        } else {
            reportSubscriptionError(subject, subscriptionReply);
        }
    }

    private <T extends Notification<?>> void establishSubscription(
            BehaviorSubject<T> subject, Class<T> responseType, EthSubscribe subscriptionReply) {
        log.debug("Subscribed to RPC events with id {}", subscriptionReply.getSubscriptionId());
        subscriptionForId.put(
                subscriptionReply.getSubscriptionId(), new WebSocketSubscription<>(subject, responseType));
    }

    private <T extends Notification<?>> String getSubscriptionId(BehaviorSubject<T> subject) {
        return subscriptionForId.entrySet().stream()
                .filter(entry -> subject.equals(entry.getValue().getSubject()))
                .map(Map.Entry::getKey)
                .findFirst()
                .orElse(null);
    }

    private <T extends Notification<?>> void reportSubscriptionError(
            BehaviorSubject<T> subject, EthSubscribe subscriptionReply) {
        Response.Error error = subscriptionReply.getError();
        log.error("Subscription request returned error: {}", error.getMessage());
        subject.onError(
                new IOException(String.format("Subscription request failed with error: %s", error.getMessage())));
    }

    // The reply was converted to the response type the request's future expects.
    @SuppressWarnings("unchecked")
    private void sendReplyToListener(WebSocketRequest request, Object reply) {
        request.getOnReply().complete(reply);
    }

    private void sendExceptionToListener(String replyStr, WebSocketRequest request, JacksonException e) {
        request.getOnReply()
                .completeExceptionally(new IOException(
                        String.format("Failed to parse '%s' as type %s", replyStr, request.getResponseType()), e));
    }

    private void processSubscriptionEvent(String replyStr, JsonNode replyJson) {
        log.debug("Processing event: {}", replyStr);
        String subscriptionId = extractSubscriptionId(replyJson);
        WebSocketSubscription subscription = subscriptionForId.get(subscriptionId);

        if (subscription != null) {
            sendEventToSubscriber(replyJson, subscription);
        } else {
            log.warn("No subscriber for WebSocket event with subscription id {}", subscriptionId);
        }
    }

    private String extractSubscriptionId(JsonNode replyJson) {
        return replyJson.get("params").get("subscription").asText();
    }

    // The event is converted to the notification type the subscription's subject expects.
    @SuppressWarnings("unchecked")
    private void sendEventToSubscriber(JsonNode replyJson, WebSocketSubscription subscription) {
        Object event = objectMapper.convertValue(replyJson, subscription.getResponseType());
        subscription.getSubject().onNext(event);
    }

    private boolean isReply(JsonNode replyJson) {
        return replyJson.has("id");
    }

    private boolean isBatchReply(JsonNode replyJson) {
        return replyJson.isArray();
    }

    private boolean isSubscriptionEvent(JsonNode replyJson) {
        return replyJson.has("method");
    }

    private JsonNode parseToTree(String replyStr) throws IOException {
        try {
            return objectMapper.readTree(replyStr);
        } catch (JacksonException e) {
            throw new IOException("Failed to parse incoming WebSocket message", e);
        }
    }

    private WebSocketRequest getAndRemoveRequest(long id) throws IOException {
        if (!requestForId.containsKey(id)) {
            throw new IOException(String.format("Received reply for unexpected request id: %d", id));
        }
        WebSocketRequest request = requestForId.get(id);
        requestForId.remove(id);
        return request;
    }

    private long getReplyId(JsonNode replyJson) throws IOException {
        JsonNode idField = replyJson.get("id");
        if (idField == null) {
            throw new IOException("'id' field is missing in the reply");
        }

        if (!idField.isIntegralNumber()) {
            if (idField.isTextual()) {
                try {
                    return Long.parseLong(idField.asText());
                } catch (NumberFormatException e) {
                    throw new IOException(
                            String.format(
                                    "Found Textual 'id' that cannot be casted to long. Input : '%s'", idField.asText()),
                            e);
                }
            } else {
                throw new IOException(String.format("'id' expected to be long, but it is: '%s'", idField.asText()));
            }
        }

        return idField.longValue();
    }

    private static URI parseURI(String serverUrl) {
        try {
            return new URI(serverUrl);
        } catch (URISyntaxException e) {
            throw new RuntimeException(String.format("Failed to parse URL: '%s'", serverUrl), e);
        }
    }

    @Override
    public <T extends Notification<?>> Flowable<T> subscribe(
            Request request, String unsubscribeMethod, Class<T> responseType) {
        // We can't use usual Observer since we can call "onError"
        // before first client is subscribed and we need to
        // preserve it
        BehaviorSubject<T> subject = BehaviorSubject.create();

        // We need to subscribe synchronously, since if we return
        // an Flowable to a client before we got a reply
        // a client can unsubscribe before we know a subscription
        // id and this can cause a race condition
        subscribeToEventsStream(request, subject, responseType);

        return subject.doOnDispose(() -> closeSubscription(subject, unsubscribeMethod))
                .toFlowable(BackpressureStrategy.BUFFER);
    }

    private <T extends Notification<?>> void subscribeToEventsStream(
            Request request, BehaviorSubject<T> subject, Class<T> responseType) {

        subscriptionRequestForId.put(request.getId(), new WebSocketSubscription<>(subject, responseType));
        try {
            send(request, EthSubscribe.class);
        } catch (IOException e) {
            log.error("Failed to subscribe to RPC events with request id {}", request.getId());
            subject.onError(e);
        }
    }

    private <T extends Notification<?>> void closeSubscription(BehaviorSubject<T> subject, String unsubscribeMethod) {
        String subscriptionId = getSubscriptionId(subject);
        if (subscriptionId != null) {
            subscriptionForId.remove(subscriptionId);
            unsubscribeFromEventsStream(subscriptionId, unsubscribeMethod);
        } else {
            log.warn("Trying to unsubscribe from a non-existing subscription. Race condition?");
        }
    }

    private void unsubscribeFromEventsStream(String subscriptionId, String unsubscribeMethod) {
        sendAsync(unsubscribeRequest(subscriptionId, unsubscribeMethod), EthUnsubscribe.class)
                .thenAccept(ethUnsubscribe ->
                        log.debug("Successfully unsubscribed from subscription with id {}", subscriptionId))
                .exceptionally(throwable -> {
                    log.error("Failed to unsubscribe from subscription with id {}", subscriptionId);
                    return null;
                });
    }

    private Request<String, EthUnsubscribe> unsubscribeRequest(String subscriptionId, String unsubscribeMethod) {
        return new Request<>(unsubscribeMethod, Collections.singletonList(subscriptionId), this, EthUnsubscribe.class);
    }

    @Override
    public void close() {
        webSocketClient.close();
        executor.shutdown();
    }

    void onWebSocketClose() {
        closeOutstandingRequests();
        closeOutstandingSubscriptions();
    }

    private void closeOutstandingRequests() {
        requestForId
                .values()
                .forEach(request ->
                        request.getOnReply().completeExceptionally(new IOException("Connection was closed")));
    }

    private void closeOutstandingSubscriptions() {
        subscriptionForId
                .values()
                .forEach(subscription -> subscription.getSubject().onError(new IOException("Connection was closed")));
    }

    // Method visible for unit-tests
    boolean isWaitingForReply(long requestId) {
        return requestForId.containsKey(requestId);
    }
}
