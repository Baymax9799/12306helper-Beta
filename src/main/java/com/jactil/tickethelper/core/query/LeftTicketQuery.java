package com.jactil.tickethelper.core.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jactil.tickethelper.core.client.TicketClient;
import okhttp3.HttpUrl;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.function.Function;

/**
 * 余票查询。只做「发请求 + 解析」，不含轮询、不含筛选——那是 engine 的事。
 */
public final class LeftTicketQuery {

    /** 12306 已把接口从 queryI 换成 queryG；旧地址会 302 过来，这里直接用新地址。 */
    private static final String BASE = "https://kyfw.12306.cn/otn/leftTicket/queryG";
    private static final String INIT_PAGE = "https://kyfw.12306.cn/otn/leftTicket/init";

    private final TicketClient client;
    /** 首次查询前先走一次 init 页面，让 12306 下发 route / RAIL_* 这类 Cookie。 */
    private volatile boolean warmedUp = false;

    public LeftTicketQuery(TicketClient client) {
        this.client = client;
    }

    public List<TrainRow> query(LocalDate date, String fromCode, String toCode) throws IOException {
        return query(date, fromCode, toCode, "ADULT", code -> null);
    }

    /** 最近一次实际发出的 URL，排障用。 */
    public String lastQueryUrl() {
        return lastQueryUrl;
    }

    private volatile String lastQueryUrl = "";

    public List<TrainRow> query(LocalDate date, String fromCode, String toCode,
                                String purposeCodes, Function<String, String> stationName) throws IOException {
        warmUp();
        // 只带 12306 前端真正会带的参数。
        // 多出来的 _json_att= 空参数会被判成非浏览器请求，302 到 error.html——
        // 这是实测出来的：同样的地址，去掉这个参数返回 200，带上就 302。
        HttpUrl url = HttpUrl.get(BASE).newBuilder()
                .addQueryParameter("leftTicketDTO.train_date", date.toString())
                .addQueryParameter("leftTicketDTO.from_station", fromCode)
                .addQueryParameter("leftTicketDTO.to_station", toCode)
                .addQueryParameter("purpose_codes", purposeCodes)
                .build();
        lastQueryUrl = url.toString();
        String body;
        try {
            body = client.getFollowOneRedirect(url.toString());
        } catch (TicketClient.RedirectedException e) {
            throw new IOException(describeRedirect(e) + " | 请求地址：" + url, e);
        }
        return TicketParser.parse(body, stationName);
    }

    /**
     * 打开查票页。缺了这一步，请求头里没有 route、Cookie 里也没有 RAIL_DEVICEID，
     * 12306 会直接 302 到 error.html——表现就是「一查就被风控」。
     */
    /** 供任务预热用：失败不抛，反正真正查询时还会再试。 */
    public void warmUpQuietly() {
        try {
            warmUp();
        } catch (IOException ignored) {
            // 预热失败无所谓，正式查询会暴露真正的原因
        }
    }

    private void warmUp() throws IOException {
        if (warmedUp) {
            return;
        }
        try {
            client.get(INIT_PAGE);
            warmedUp = true;
        } catch (TicketClient.RedirectedException e) {
            throw new IOException(describeRedirect(e), e);
        }
    }

    private static String describeRedirect(TicketClient.RedirectedException e) {
        String location = e.location == null ? "" : e.location;
        if (location.contains("error.html")) {
            return "12306 把这个请求当成异常流量了（跳到了 error.html）。"
                    + "常见原因：登录态过期、缺少设备指纹 Cookie、或请求太快。重新扫码登录后再试。";
        }
        if (location.contains("login")) {
            return "登录态已失效，请重新扫码登录";
        }
        return "12306 返回了跳转（" + location + "），请重新登录后再试";
    }

    /** 供单测直接喂 JSON。 */
    static List<TrainRow> parseForTest(String json) throws IOException {
        return TicketParser.parse(json, code -> code);
    }

    static String toJson(String rawLine, String fromName, String toName) {
        try {
            return new ObjectMapper().writeValueAsString(java.util.Map.of(
                    "data", java.util.Map.of(
                            "result", List.of(rawLine),
                            "map", java.util.Map.of("IZQ", fromName, "IOQ", toName))));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
