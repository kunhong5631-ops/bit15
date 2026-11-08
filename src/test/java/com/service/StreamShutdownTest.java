package com.service;

import com.Bit15;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.FileWriter;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stopping the app (e.g. a container stop) must not reconnect the Kalshi WebSockets. Spring closes the
 * shared Reactor Netty resources before it destroys the streams, which used to drop the sockets while the
 * streams were still running: they logged "reconnecting (attempt 1): ... closed by server" and opened a new
 * connection in the middle of shutdown.
 */
class StreamShutdownTest {
    private final MockWebServer kalshi = new MockWebServer();
    private final AtomicInteger openSockets = new AtomicInteger();
    private final List<WebSocket> serverSockets = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        serverSockets.forEach(ws -> ws.close(1000, "test over")); // otherwise shutdown() waits on their handlers
        kalshi.shutdown();
    }

    @Test
    void closingTheAppDoesNotReconnectTheStreams(@TempDir Path dir) throws Exception {
        for (int i = 0; i < 10; i++) {
            kalshi.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
                @Override
                public void onOpen(WebSocket webSocket, Response response) {
                    serverSockets.add(webSocket);
                    openSockets.incrementAndGet();
                }
            }));
        }
        kalshi.start();
        Path key = dir.resolve("key.pem");
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        try (JcaPEMWriter pem = new JcaPEMWriter(new FileWriter(key.toFile()))) {
            pem.writeObject(gen.generateKeyPair().getPrivate());
        }
        String wsUrl = kalshi.url("/trade-api/ws/v2").toString().replaceFirst("^http", "ws");

        // No Spring profile: KalshiOrderBookStream and BrtiIndexStream (strat1.enabled defaults to true) both connect
        ConfigurableApplicationContext app = new SpringApplicationBuilder(Bit15.class).run(
                "--server.port=0",
                "--betting.wsUrl=" + wsUrl,
                "--betting.accessKey=test-key",
                "--betting.privateKeyPath=" + key,
                "--ledger.dir=" + dir,
                "--bot.name=shutdown-test",
                "--logging.file.name="); // no log file: Windows can't delete the temp dir while logback holds it

        long deadline = System.currentTimeMillis() + 10_000;
        while (openSockets.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertEquals(2, openSockets.get(), "both streams should connect once");
        int connectionsBeforeStop = kalshi.getRequestCount();

        app.close();
        Thread.sleep(3_000); // longer than the first reconnect backoff (1s + jitter)

        assertEquals(connectionsBeforeStop, kalshi.getRequestCount(), "a stream reconnected during or after shutdown");
    }
}
