package com.jactil.tickethelper.web;

import com.jactil.tickethelper.core.config.AppPaths;
import com.jactil.tickethelper.core.config.Settings;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 「需要重新登录」必须能被清除，否则一次失败会永远显示红字。 */
class NeedReloginStateTest {

    @TempDir
    Path tmp;

    private Javalin app;
    private AppContext ctx;
    private String base;

    @BeforeEach
    void setUp() throws Exception {
        ctx = AppContext.boot(AppPaths.resolve(tmp.resolve("data").toString(), "unused"));
        app = App.create(ctx).start("127.0.0.1", 0);
        base = "http://127.0.0.1:" + app.port();

    }

    @AfterEach
    void tearDown() {
        app.stop();
        ctx.close();
    }

    private String me() throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(base + "/api/auth/me")).GET().build(),
                HttpResponse.BodyHandlers.ofString()).body();
    }

    @Test
    void flagIsClearedOnceRequestsSucceedAgain() throws Exception {
        ctx.markNeedRelogin("一次失败");
        assertTrue(me().contains("\"needsRelogin\":true"));

        ctx.clearNeedRelogin();

        assertFalse(ctx.needReloginReason() != null && !ctx.needReloginReason().isEmpty());
        assertTrue(me().contains("\"needsRelogin\":false"), me());
    }

    @Test
    void successDoesNotWipeAnActiveFailure() throws Exception {
        ctx.markNeedRelogin("仍然失败");
        // 没有成功事件，标记必须还在
        assertTrue(me().contains("\"needsRelogin\":true"));
    }

    @Test
    void loggingOutClearsTheFlag() throws Exception {
        ctx.markNeedRelogin("失败");

        ctx.markLoggedOut();

        assertTrue(me().contains("\"needsRelogin\":false"), me());
    }
}
