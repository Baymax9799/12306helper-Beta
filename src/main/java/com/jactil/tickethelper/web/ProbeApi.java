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
            Step probeQuery = step(ctx, String.format(QUERY, date));

            // 再跑一次「界面查询」走的同一条代码路径，两边结果放一起好对比
            Step uiQuery;
            try {
                ctx.query.query(LocalDate.parse(date), "GZQ", "IOQ", "ADULT", ctx.stations::nameOf);
                uiQuery = new Step(200, null, ctx.query.lastQueryUrl());
            } catch (java.io.IOException e) {
                uiQuery = new Step(-1, null, e.getMessage());
            }

            if (uiQuery.status() == 200 || probeQuery.status() == 200 || init.status() == 200) {
                ctx.clearNeedRelogin();
            }

            boolean hasRail = ctx.client.store().railDeviceId() != null;
            String verdict;
            if (probeQuery.status() == 200 && uiQuery.status() != 200) {
                verdict = "探针能过、界面查询不能过：两者参数不同，看 probeUrl 和 uiQuery 的差别";
            } else if (uiQuery.status() == 200) {
                verdict = "会话正常，界面查询应该能出票";
            } else if (uiQuery.note() != null && uiQuery.note().contains("error.html")) {
                verdict = "用户查询被跳到 error.html：看下面 uiQuery 里的请求地址和提示";
            } else {
                verdict = "两个查询都失败，看 uiQuery 的原文";
            }

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("hasRailDeviceId", hasRail);
            out.put("cookieNames", cookieNames);
            out.put("initPage", init);
            out.put("probeQuery", probeQuery);
            out.put("probeUrl", String.format(QUERY, date));
            out.put("uiQuery", uiQuery);
            out.put("lastQueryUrl", ctx.query.lastQueryUrl());
            out.put("verdict", verdict);
            log.info("会话体检：rail={} init={} probe={} ui={} → {}", hasRail, init.status(),
                    probeQuery.status(), uiQuery.status(), verdict);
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
