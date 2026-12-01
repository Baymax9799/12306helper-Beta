package com.jactil.tickethelper.web;

import com.jactil.tickethelper.core.client.TicketClient;
import io.javalin.Javalin;
import okhttp3.Cookie;
import okhttp3.HttpUrl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话体检：把「打开查票页」和「真的查一次余票」分别跑一遍，
 * 把 HTTP 状态、跳转地址、当前 Cookie 名字都摊出来。
 *
 * <p>用途是回答「到底是登录过期、缺设备指纹，还是 TLS/风控」，而不是再猜一次。
 */
public final class ProbeApi {

    private static final Logger log = LoggerFactory.getLogger(ProbeApi.class);
    private static final HttpUrl SITE = HttpUrl.get("https://kyfw.12306.cn/");
    private static final String INIT = "https://kyfw.12306.cn/otn/leftTicket/init";
    private static final String QUERY = "https://kyfw.12306.cn/otn/leftTicket/queryG"
            + "?leftTicketDTO.train_date=%s&leftTicketDTO.from_station=GZQ"
            + "&leftTicketDTO.to_station=IOQ&purpose_codes=ADULT";

    private ProbeApi() {
    }

    record Step(int status, String location, String note) {
    }

    public static void register(Javalin app, AppContext ctx) {
        app.post("/api/auth/probe", c -> {
            List<String> cookieNames = new ArrayList<>();
            for (Cookie cookie : ctx.client.store().loadForRequest(SITE)) {
                cookieNames.add(cookie.name());
            }

            Step init = step(ctx, INIT);
            String date = LocalDate.now().plusDays(1).toString();
            Step query = step(ctx, String.format(QUERY, date));

            // 探针成功即代表会话可用，顺手把之前的红字清掉
            if (query.status() == 200 || init.status() == 200) {
                ctx.clearNeedRelogin();
            }

            boolean hasRail = ctx.client.store().railDeviceId() != null;
            String verdict;
            if (query.status() == 200) {
                verdict = hasRail
                        ? "会话正常，可以查票"
                        : "会话可用：余票接口返回 200。没有 RAIL_DEVICEID 不影响查询";
            } else if (query.location() != null && query.location().contains("error.html")) {
                verdict = hasRail
                        ? "有设备指纹但请求仍被拒：多半是 TLS 指纹或 IP 被风控，纯 HTTP 客户端绕不过"
                        : "缺 RAIL_DEVICEID 设备指纹，且请求被拒：需要用浏览器登录或粘贴浏览器 Cookie";
            } else if (query.location() != null && query.location().contains("login")) {
                verdict = "会话已过期，重新扫码登录即可";
            } else {
                verdict = "未知情况，看下面的状态码和跳转地址";
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("hasRailDeviceId", hasRail);
            out.put("cookieNames", cookieNames);
            out.put("initPage", init);
            out.put("queryTicket", query);
            out.put("verdict", verdict);
            log.info("会话体检：rail={} cookies={} init={} query={} → {}", hasRail, cookieNames,
                    init.status(), query.status(), verdict);
            c.json(out);
        });
    }

    private static Step step(AppContext ctx, String url) {
        try {
            String body = ctx.client.getFollowOneRedirect(url);
            String note = body == null ? "" : body.substring(0, Math.min(80, body.length()));
            return new Step(200, null, note);
        } catch (TicketClient.RedirectedException e) {
            return new Step(e.status, e.location, "被跳转");
        } catch (java.io.IOException e) {
            return new Step(-1, null, e.getMessage());
        }
    }
}
