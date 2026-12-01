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

            Step uiQuery = runQuery(ctx, date);
            // 第二个参数是同一个接口、但把 12306 前端不会带的空参数加上去，
            // 用来验证「多一个参数就被拒」这个结论
            Step withExtraParam = runQueryWithExtraParam(ctx, date);

            if (uiQuery.status() == 200) {
                ctx.clearNeedRelogin();
            }

            boolean hasRail = ctx.client.store().railDeviceId() != null;
            String verdict;
            if (uiQuery.status() == 200) {
                verdict = "查询正常，可以直接出票";
            } else if (withExtraParam.status() == 200) {
                verdict = "干净的地址被拒、带参数的能过：参数处理有问题";
            } else if (withExtraParam.note() != null && withExtraParam.note().contains("error.html")) {
                verdict = "两个地址都被判异常流量：会话或 IP 层面被拦，不是参数问题";
            } else {
                verdict = "两个查询都失败，看下面的原文";
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("hasRailDeviceId", hasRail);
            out.put("cookieNames", cookieNames);
            out.put("initPage", init);
            out.put("uiQuery", uiQuery);
            out.put("cleanUrl", ctx.query.lastQueryUrl());
            out.put("withExtraParam", withExtraParam);
            out.put("verdict", verdict);
            log.info("会话体检：rail={} init={} clean={} extra={} → {}", hasRail, init.status(),
                    uiQuery.status(), withExtraParam.status(), verdict);
            c.json(out);
        });
    }

    /** 走界面查询的同一条代码路径。 */
    private static Step runQuery(AppContext ctx, String date) {
        try {
            ctx.query.query(LocalDate.parse(date), "GZQ", "IOQ", "ADULT", ctx.stations::nameOf);
            return new Step(200, null, ctx.query.lastQueryUrl());
        } catch (java.io.IOException e) {
            return new Step(-1, null, e.getMessage());
        }
    }

    /** 对照：同一个接口，额外追加一个空参数，验证是不是它导致的 302。 */
    private static Step runQueryWithExtraParam(AppContext ctx, String date) {
        String url = "https://kyfw.12306.cn/otn/leftTicket/queryG"
                + "?leftTicketDTO.train_date=" + date
                + "&leftTicketDTO.from_station=GZQ&leftTicketDTO.to_station=IOQ"
                + "&purpose_codes=ADULT&_json_att=";
        return step(ctx, url);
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
