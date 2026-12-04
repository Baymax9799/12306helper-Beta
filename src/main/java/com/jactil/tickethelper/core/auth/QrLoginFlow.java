package com.jactil.tickethelper.core.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jactil.tickethelper.core.client.TicketClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.Map;

/**
 * 扫码登录。
 *
 * <p>流程复用上游 JavaFx-TicketHelper 已验证的调用顺序：
 * create-qr64 拿 UUID 与 base64 图片 → 轮询 checkqr → result_code=2 时
 * 用 uamtk → uamauthclient 换 tk，最后 initMy12306Api 取用户名。
 *
 * <p>不碰密码、不碰滑块，是这套系统在无头环境里唯一可靠的登录方式。
 */
public final class QrLoginFlow {

    private static final Logger log = LoggerFactory.getLogger(QrLoginFlow.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public record QrCode(String uuid, String imageBase64) {
    }

    public enum State {
        /** 还没扫 */
        WAITING,
        /** 已扫，等手机确认 */
        SCANNED,
        /** 已扫码确认，正在换票（认证链需要连续请求几个接口，约 5-15 秒） */
        CONFIRMING,
        /** 登录成功，Cookie 已落地 */
        LOGGED_IN,
        /** 二维码过期 */
        EXPIRED,
        /** 服务端返回了别的错误 */
        FAILED
    }

    public record PollResult(State state, String username, String message) {
    }

    private final TicketClient client;

    /** 后台认证链的进度：null 表示没在跑，空串表示成功但没取到用户名。 */
    private volatile String authChainResult;
    private volatile String authChainError;
    private volatile boolean authChainRunning;
    private final String base;

    public QrLoginFlow(TicketClient client) {
        this(client, "https://kyfw.12306.cn");
    }

    public QrLoginFlow(TicketClient client, String base) {
        this.client = client;
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    /** 建码。第一次调用会先访问登录页拿到基础 Cookie。 */
    public QrCode create() throws IOException {
        ensureSession();
        String body = client.post(base + "/passport/web/create-qr64", Map.of("appid", "otn"));
        JsonNode root = JSON.readTree(body);
        int code = root.path("result_code").asInt(-1);
        if (code != 0) {
            throw new IOException("生成二维码失败：" + root.path("result_message").asText(body));
        }
        String uuid = root.path("uuid").asText("");
        String image = root.path("image").asText("");
        if (uuid.isEmpty() || image.isEmpty()) {
            throw new IOException("二维码响应缺少 uuid/image");
        }
        log.info("二维码已生成 uuid={}", uuid);
        return new QrCode(uuid, image);
    }

    public PollResult poll(String uuid) throws IOException {
        // 后台认证链已完成：直接把结果返回
        if (authChainResult != null) {
            String u = authChainResult;
            authChainResult = null;
            return new PollResult(State.LOGGED_IN, u, "登录成功");
        }
        if (authChainError != null) {
            String err = authChainError;
            authChainError = null;
            return new PollResult(State.FAILED, null, "登录失败：" + err);
        }

        String body = client.post(base + "/passport/web/checkqr", Map.of("uuid", uuid, "appid", "otn"));
        JsonNode root = JSON.readTree(body);
        int code = root.path("result_code").asInt(-1);
        return switch (code) {
            case 0 -> new PollResult(State.WAITING, null, "等待扫码");
            case 1 -> new PollResult(State.SCANNED, null, "请在手机上确认登录");
            case 2 -> {
                // 认证链要连续打好几个接口，同步跑会把这次轮询卡住十几秒，
                // 前端看起来就是「一直等待扫码」。改成后台跑，这里立刻返回。
                startAuthChain(root.path("uamtk").asText(""));
                yield new PollResult(State.CONFIRMING, null, "手机已确认，正在完成登录…");
            }
            case 3 -> new PollResult(State.EXPIRED, null, "二维码已过期，请重新生成");
            default -> new PollResult(State.FAILED, null,
                    root.path("result_message").asText("未知状态：" + code));
        };
    }

    /** 后台跑认证链；重复调用只启动一次。 */
    private void startAuthChain(String loginUamtk) {
        if (authChainRunning || authChainResult != null) {
            return;
        }
        authChainRunning = true;
        Thread worker = new Thread(() -> {
            try {
                String username = completeAuthChain(loginUamtk);
                confirmSession();
                authChainResult = username == null ? "" : username;
                log.info("扫码登录成功，用户={}", username);
            } catch (Exception e) {
                authChainError = e.getMessage();
                log.warn("扫码登录认证链失败：{}", e.getMessage());
            } finally {
                authChainRunning = false;
            }
        }, "qr-auth-chain");
        worker.setDaemon(true);
        worker.start();
    }

    /** 换票 + 取用户信息：与短信登录共用同一条链。 */
    private String completeAuthChain(String loginUamtk) {
        return AuthChain.complete(client, base, loginUamtk);
    }

    /**
     * 登录成功后把 12306 的登录态页再走一遍。
     *
     * <p>扫码登录时 Cookie 由 checkqr 和 uamauthclient 两步先后下发，
     * 只靠这两步有时拿不全（缺 `_passport_session` 或路由 Cookie），
     * 表现为「登录成功但刷新页面又变未登录」。这里补一次页面请求，
     * 让 12306 把该发的 Cookie 都发齐，再统一落盘。
     */
    private void confirmSession() {
        for (String page : new String[]{
                "/otn/view/index.html",
                "/otn/leftTicket/init"}) {
            try {
                client.get(base + page);
            } catch (Exception ignored) {
                // 任一页失败不影响已拿到的 Cookie
            }
        }
    }

    private void ensureSession() throws IOException {
        client.get(base + "/otn/resources/login.html");
        client.post(base + "/otn/login/conf", Map.of());
    }
}
