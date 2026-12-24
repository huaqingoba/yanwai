package dev.jev.wechatmood.mcp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class LocalMcpHttpServer implements AutoCloseable {
    interface Handler {
        Response handle(String body, Map<String, String> headers) throws Exception;
    }

    static final class Response {
        private final int status;
        private final String contentType;
        private final String body;
        private final String sessionId;

        Response(int status, String contentType, String body, String sessionId) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
            this.sessionId = sessionId;
        }

        int getStatus() { return status; }
        String getContentType() { return contentType; }
        String getBody() { return body; }
        String getSessionId() { return sessionId; }
    }

    private final HttpServer server;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    LocalMcpHttpServer(Handler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.createContext("/mcp", exchange -> respond(exchange, handler));
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"; }

    private void respond(HttpExchange exchange, Handler handler) throws IOException {
        try {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", exchange.getRequestHeaders().getFirst("Authorization"));
            headers.put("Mcp-Session-Id", exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
            Response response = handler.handle(body, headers);
            if (response.getContentType() != null && !response.getContentType().isBlank()) {
                exchange.getResponseHeaders().add("Content-Type", response.getContentType());
            }
            if (response.getSessionId() != null) {
                exchange.getResponseHeaders().add("Mcp-Session-Id", response.getSessionId());
            }
            byte[] bytes = response.getBody().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(response.getStatus(), bytes.length == 0 ? -1 : bytes.length);
            if (bytes.length > 0) exchange.getResponseBody().write(bytes);
        } catch (Exception error) {
            byte[] bytes = "local test handler failed".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, bytes.length);
            exchange.getResponseBody().write(bytes);
        } finally {
            exchange.close();
        }
    }

    @Override public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
