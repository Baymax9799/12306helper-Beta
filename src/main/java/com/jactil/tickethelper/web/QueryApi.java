package com.jactil.tickethelper.web;

import com.jactil.tickethelper.core.query.SeatInfo;
import com.jactil.tickethelper.core.query.TrainRow;
import io.javalin.Javalin;

import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 立即查询余票（不建任务），用于页面上的「先看看有没有票」。 */
public final class QueryApi {

    private static final int MAX_TRAINS = 200;

    private QueryApi() {
    }

    public record QueryRequest(String date, String from, String to,
                               java.util.List<String> fromCodes, java.util.List<String> toCodes) {
    }

    public static void register(Javalin app, AppContext ctx) {
        app.post("/api/query", c -> {
            QueryRequest req = c.bodyAsClass(QueryRequest.class);
            if (req == null || req.date() == null || req.from() == null || req.to() == null) {
                throw ApiException.badRequest("需要 date / from / to");
            }
            LocalDate date;
            try {
                date = LocalDate.parse(req.date());
            } catch (RuntimeException e) {
                throw ApiException.badRequest("日期格式必须是 yyyy-MM-dd：" + req.date());
            }
            LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
            if (date.isBefore(today)) {
                throw ApiException.badRequest("不能查过去的日期");
            }
            if (date.isAfter(today.plusDays(14))) {
                throw ApiException.badRequest("12306 只放 15 天内的票，最远能查到 " + today.plusDays(14));
            }
            List<String> fromCodes = codes(ctx, req.fromCodes());
            List<String> toCodes = codes(ctx, req.toCodes());
            String from = fromCodes.isEmpty() ? resolve(ctx, req.from()) : fromCodes.get(0);
            String to = toCodes.isEmpty() ? resolve(ctx, req.to()) : toCodes.get(0);
            if (from.equals(to)) {
                throw ApiException.badRequest("出发站和到达站不能相同");
            }
            if (fromCodes.isEmpty()) {
                fromCodes = List.of(from);
            }
            if (toCodes.isEmpty()) {
                toCodes = List.of(to);
            }
            if (!ctx.loggedIn()) {
                throw ApiException.conflict("还没登录 12306，请先扫码登录");
            }
            // 一个出发站 × 一个到达站算一次查询；最多 3×3，避免把 12306 打太狠
            Set<String> seen = new java.util.LinkedHashSet<>();
            List<TrainRow> trains = new ArrayList<>();
            int queried = 0;
            try {
                outer:
                for (String f : fromCodes.subList(0, Math.min(3, fromCodes.size()))) {
                    for (String t : toCodes.subList(0, Math.min(3, toCodes.size()))) {
                        if (f.equals(t)) {
                            continue;
                        }
                        if (queried > 0 && !ctx.limiter.acquire()) {
                            break outer;
                        }
                        queried++;
                        for (TrainRow row : ctx.query.query(date, f, t, "ADULT", ctx.stations::nameOf)) {
                            // 同一趟车可能被多个站组合返回，按车次去重
                            if (seen.add(row.trainNo())) {
                                trains.add(row);
                            }
                        }
                    }
                }
                ctx.clearNeedRelogin();
            } catch (IOException e) {
                if (e.getCause() instanceof com.jactil.tickethelper.core.client.TicketClient.RedirectedException) {
                    // 名义上登录着、实际被拦了：标记出来，前端据此提示「重新登录」并展开登录卡片
                    ctx.markNeedRelogin(e.getMessage());
                    throw ApiException.conflict(e.getMessage());
                }
                // 已经查到一部分就先把结果给出去，别因为一个组合失败整页空白
                if (trains.isEmpty()) {
                    throw ApiException.serverError("查询失败：" + e.getMessage());
                }
            }
            trains.sort(java.util.Comparator.comparing(TrainRow::startTime));
            List<Map<String, Object>> out = new ArrayList<>();
            for (TrainRow t : trains) {
                if (out.size() >= MAX_TRAINS) {
                    break;
                }
                out.add(view(t));
            }
            c.json(Map.of("count", out.size(), "total", trains.size(), "trains", out));
        });
    }

    /** 前端传来的站码列表：只保留认识的，去重。 */
    private static List<String> codes(AppContext ctx, java.util.List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream()
                .filter(java.util.Objects::nonNull)
                .map(String::trim)
                .map(String::toUpperCase)
                .filter(code -> code.length() == 3 && ctx.stations.knows(code))
                .distinct()
                .collect(java.util.stream.Collectors.toList());
    }

    private static String resolve(AppContext ctx, String raw) {
        String v = raw.trim();
        if (v.length() == 3 && ctx.stations.knows(v.toUpperCase())) {
            return v.toUpperCase();
        }
        return ctx.stations.codeOf(v).orElseThrow(() -> {
            // 用户很可能填的是城市名（广州）而不是具体车站（广州南），把候选列出来
            var candidates = ctx.stations.search(v, 6);
            if (candidates.isEmpty()) {
                return ApiException.badRequest("没有这个车站：" + v);
            }
            String options = candidates.stream()
                    .map(s -> s.name() + "(" + s.code() + ")")
                    .collect(java.util.stream.Collectors.joining("、"));
            return ApiException.badRequest("「" + v + "」不是一个具体车站，请从下拉里选： " + options);
        });
    }

    static Map<String, Object> view(TrainRow t) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("trainNo", t.trainNo());
        out.put("from", t.fromCode());
        out.put("fromName", t.fromName());
        out.put("to", t.toCode());
        out.put("toName", t.toName());
        out.put("startTime", t.startTime());
        out.put("arriveTime", t.arriveTime());
        out.put("duration", t.duration());
        Map<String, Object> seats = new LinkedHashMap<>();
        for (Map.Entry<String, SeatInfo> e : t.seats().entrySet()) {
            SeatInfo s = e.getValue();
            if (!s.exists()) {
                continue;
            }
            Map<String, Object> seat = new LinkedHashMap<>();
            seat.put("count", s.count());
            seat.put("raw", s.raw());
            seat.put("available", s.available());
            java.math.BigDecimal price = t.price(e.getKey());
            seat.put("price", price == null ? null : price.toPlainString());
            seats.put(e.getKey(), seat);
        }
        out.put("seats", seats);
        return out;
    }
}
