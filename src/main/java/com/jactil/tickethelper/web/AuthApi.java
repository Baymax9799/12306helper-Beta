package com.jactil.tickethelper.web;

import com.jactil.tickethelper.core.auth.QrLoginFlow;
import io.javalin.Javalin;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 12306 登录（扫码 / 短信 / 粘贴 Cookie）。
 *
 * <p>服务本身不做口令鉴权：它设计成只跑在局域网里，看得见端口就进得来。
 * 要对外暴露请套一层反向代理做认证。
 */
public final class AuthApi {

    private AuthApi() {
    }

    public record CookieImport(String cookieHeader) {
    }

    public record SmsSend(String username) {
    }

    public record SmsLogin(String username, String password, String smsCode) {
    }

    public static void register(Javalin app, AppContext ctx) {
        app.get("/api/auth/me", c -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("loggedIn12306", ctx.loggedIn());
            out.put("needsRelogin", ctx.needReloginReason() != null);
            out.put("needReloginReason", ctx.needReloginReason() == null ? "" : ctx.needReloginReason());
            Instant expiresAt = ctx.sessionExpiresAt();
            out.put("sessionExpiresAt", expiresAt == null ? null : expiresAt.toString());
            c.json(out);
        });

        // ---------- 12306 登录 ----------

        app.post("/api/auth/qr", c -> {
            try {
                QrLoginFlow.QrCode qr = ctx.qrLogin.create();
                c.json(Map.of("uuid", qr.uuid(), "imageBase64", qr.imageBase64()));
            } catch (java.io.IOException e) {
                throw ApiException.serverError("生成二维码失败：" + e.getMessage());
            }
        });

        app.get("/api/auth/qr/{uuid}", c -> {
            String uuid = c.pathParam("uuid");
            try {
                QrLoginFlow.PollResult r = ctx.qrLogin.poll(uuid);
                if (r.state() == QrLoginFlow.State.LOGGED_IN) {
                    ctx.markLoggedIn(r.username());
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("state", r.state().name());
                out.put("message", r.message());
                out.put("username", r.username());
                out.put("loggedIn12306", ctx.loggedIn());
                c.json(out);
            } catch (java.io.IOException e) {
                throw ApiException.serverError("查询扫码状态失败：" + e.getMessage());
            }
        });

        app.post("/api/auth/sms/send", c -> {
            SmsSend body = c.bodyAsClass(SmsSend.class);
            if (body == null || body.username() == null || body.username().isBlank()) {
                throw ApiException.badRequest("请填写 12306 手机号/用户名");
            }
            try {
                var result = ctx.smsLogin.sendCode(body.username().trim());
                if (!result.ok()) {
                    throw ApiException.badRequest(result.message());
                }
                c.json(Map.of("ok", true, "message", result.message()));
            } catch (java.io.IOException e) {
                throw ApiException.serverError("发送短信验证码失败：" + e.getMessage());
            }
        });

        app.post("/api/auth/sms/login", c -> {
            SmsLogin body = c.bodyAsClass(SmsLogin.class);
            if (body == null || body.username() == null || body.password() == null
                    || body.smsCode() == null) {
                throw ApiException.badRequest("需要 username / password / smsCode");
            }
            try {
                var result = ctx.smsLogin.login(body.username().trim(), body.password(),
                        body.smsCode().trim());
                if (!result.ok()) {
                    throw ApiException.unauthorized(result.message());
                }
                ctx.markLoggedIn(result.username());
                c.json(Map.of("ok", true, "username",
                        result.username() == null ? "" : result.username()));
            } catch (java.io.IOException e) {
                throw ApiException.serverError("短信登录失败：" + e.getMessage());
            }
        });

        app.post("/api/auth/cookie", c -> {
            CookieImport body = c.bodyAsClass(CookieImport.class);
            if (body == null || body.cookieHeader() == null || body.cookieHeader().isBlank()) {
                throw ApiException.badRequest("请粘贴 Cookie 字符串");
            }
            int n = ctx.client.store().loadFromHeader(body.cookieHeader());
            if (n == 0) {
                throw ApiException.badRequest("没解析出任何 Cookie，格式应为 a=1; b=2");
            }
            ctx.markLoggedIn("");
            c.json(Map.of("imported", n));
        });

        app.post("/api/auth/12306/logout", c -> {
            ctx.markLoggedOut();
            c.json(Map.of("ok", true));
        });
    }
}
