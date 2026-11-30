package com.jactil.tickethelper.core.client;

import com.jactil.tickethelper.core.time.ServerClock;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 302 的区分：接口改名属于正常跳转，跳 error.html 才是真被拒。 */
class TicketClientRedirectTest {

    @TempDir
    Path tmp;

    private MockWebServer server;
    private TicketClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        client = new TicketClient(PersistentCookieStore.open(tmp.resolve("c.json")), new ServerClock());
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    private String url(String path) {
        return server.url(path).toString();
    }

    @Test
    void followsSameSiteRedirectAndReturnsData() throws IOException {
        // 12306 把 queryI 302 到 queryG 的情形（同站、非 error/login）
        server.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", url("/otn/leftTicket/queryG?x=1")));
        server.enqueue(new MockResponse().setBody("{\"data\":{\"result\":[]}}"));

        String body = client.getFollowOneRedirect(url("/otn/leftTicket/queryI"));

        assertTrue(body.contains("\"result\""));
        assertEquals(2, server.getRequestCount(), "应该跟一次跳转再取数据");
    }

    @Test
    void errorHtmlRedirectStillThrows() {
        server.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", url("/otn/error.html")));

        assertThrows(TicketClient.RedirectedException.class,
                () -> client.getFollowOneRedirect(url("/otn/leftTicket/queryG")));
    }

    @Test
    void loginRedirectStillThrows() {
        server.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", url("/otn/resources/login.html")));

        assertThrows(TicketClient.RedirectedException.class,
                () -> client.getFollowOneRedirect(url("/otn/leftTicket/queryG")));
    }

    @Test
    void secondRedirectIsNotFollowedForever() {
        server.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", url("/otn/leftTicket/queryH")));
        server.enqueue(new MockResponse().setResponseCode(302)
                .setHeader("Location", url("/otn/leftTicket/queryZ")));

        assertThrows(TicketClient.RedirectedException.class,
                () -> client.getFollowOneRedirect(url("/otn/leftTicket/queryG")));
    }
}
