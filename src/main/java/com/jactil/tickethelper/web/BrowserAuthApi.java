package com.jactil.tickethelper.web;

import com.jactil.tickethelper.core.browser.BrowserLogin;
import io.javalin.Javalin;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 浏览器登录：用容器里的 Chromium 走完 12306 登录，再把 Cookie 交给 HTTP 客户端。
 *
 * <p>首次启动浏览器要下 Chromium、初始化配置，可能十几秒；用后台线程跑，
 * 接口立刻返回「启动中」，前端轮询状态，避免请求一直挂着看起来像没反应。
 */
public final class BrowserAuthApi {

    private BrowserAuthApi() {
    }

    public enum Phase {
        /** 浏览器还在启动 */
        STARTING,
        /** 已出二维码，等扫 */
        READY,
        /** 登录成功 */
        LOGGED_IN,
        /** 超时或失败 */
        FAILED
    }

    public record State(Phase phase, String id, String imageBase64, String message, String username) {
    }

    private static volatile State current = new State(Phase.STARTING, null, null, "未开始", "");

    public static void register(Javalin app, AppContext ctx) {
        app.post("/api/auth/qr/browser", c -> {
            // 后台线程启动，立刻返回
            current = new State(Phase.STARTING, null, null, "正在启动浏览器（首次大约需要 10-20 秒）…", "");
            Thread worker = new Thread(() -> {
                try {
                    BrowserLogin.Started started = ctx.browserLogin.start();
                    current = new State(Phase.READY, started.id(), started.imageBase64(),
                            "请用 12306 App 扫码", "");
                } catch (Throwable e) {
                    current = new State(Phase.FAILED, null, null,
                            String.valueOf(e.getMessage()), "");
                }
            }, "browser-login-start");
            worker.setDaemon(true);
            worker.start();
            c.json(Map.of("accepted", true));
        });

        app.get("/api/auth/qr/browser/state", c -> {
            State s = current;
            if (s.phase() == Phase.READY && s.id() != null) {
                BrowserLogin.Poll poll = ctx.browserLogin.poll(s.id());
                switch (poll.state()) {
                    case LOGGED_IN -> {
                        ctx.markLoggedIn(poll.username());
                        current = new State(Phase.LOGGED_IN, null, null, poll.message(), poll.username());
                    }
                    case EXPIRED, FAILED ->
                            current = new State(Phase.FAILED, null, null, poll.message(), "");
                    default -> current = new State(Phase.READY, s.id(), s.imageBase64(), poll.message(), "");
                }
            }
            State out = current;
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("phase", out.phase().name());
            body.put("message", out.message());
            body.put("imageBase64", out.imageBase64());
            body.put("username", out.username() == null ? "" : out.username());
            body.put("loggedIn12306", ctx.loggedIn());
            c.json(body);
        });

        // 保留旧的按 id 轮询接口，兼容已打开的页面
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
