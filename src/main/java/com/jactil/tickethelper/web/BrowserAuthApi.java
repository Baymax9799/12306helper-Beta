package com.jactil.tickethelper.web;

import com.jactil.tickethelper.core.browser.BrowserLogin;
import io.javalin.Javalin;

import java.util.LinkedHashMap;
import java.util.Map;

/** 浏览器登录：用容器里的 Chromium 走完 12306 登录，再把 Cookie 交给 HTTP 客户端。 */
public final class BrowserAuthApi {

    private BrowserAuthApi() {
    }

    public static void register(Javalin app, AppContext ctx) {
        app.post("/api/auth/qr/browser", c -> {
            try {
                BrowserLogin.Started started = ctx.browserLogin.start();
                c.json(Map.of("id", started.id(),
                        "imageBase64", started.imageBase64(),
                        "selector", started.selector()));
            } catch (Exception e) {
                String msg = String.valueOf(e.getMessage());
                boolean missing = msg.contains("Executable doesn't exist")
                        || msg.contains("ENOENT")
                        || msg.contains("browserType.launch");
                if (missing) {
                    throw ApiException.serverError("当前镜像里没有浏览器（精简版）。"
                            + "要么换成 :browser 标签的镜像，要么用「粘贴浏览器 Cookie」登录。");
                }
                throw ApiException.serverError("启动浏览器失败：" + msg);
            }
        });

        app.get("/api/auth/qr/browser/{id}", c -> {
            BrowserLogin.Poll poll = ctx.browserLogin.poll(c.pathParam("id"));
            if (poll.state() == BrowserLogin.State.LOGGED_IN) {
                ctx.markLoggedIn(poll.username());
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("state", poll.state().name());
            out.put("message", poll.message());
            out.put("username", poll.username() == null ? "" : poll.username());
            out.put("loggedIn12306", ctx.loggedIn());
            c.json(out);
        });
    }
}
