package com.jactil.tickethelper.core.browser;

import com.jactil.tickethelper.core.client.PersistentCookieStore;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 用真实 Chromium 完成 12306 登录。
 *
 * <p>存在的理由：12306 会校验设备指纹（RAIL_DEVICEID，由页面 JS 计算）和 TLS 指纹。
 * 纯 HTTP 客户端两样都没有，所以查询会被 302 到 error.html——扫码多少次都一样。
 * 这里让浏览器把登录和指纹都做完，再把 Cookie 交给 HTTP 客户端。
 *
 * <p>比较重：Chromium 常驻内存约 300MB，登录完成后立刻关闭。
 */
public final class BrowserLogin implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BrowserLogin.class);
    private static final String LOGIN_URL = "https://kyfw.12306.cn/otn/resources/login.html";
    private static final long QR_TTL_MS = 100_000;

    private final PersistentCookieStore cookieStore;

    private Session session;

    public BrowserLogin(PersistentCookieStore cookieStore) {
        this.cookieStore = cookieStore;
    }

    public record Started(String id, String imageBase64) {
    }

    public enum State {
        WAITING, LOGGED_IN, EXPIRED, FAILED
    }

    public record Poll(State state, String username, String message) {
    }

    private static final class Session {
        final String id = UUID.randomUUID().toString().replace("-", "");
        final long startedAt = System.currentTimeMillis();
        Playwright playwright;
        Browser browser;
        BrowserContext context;
        Page page;
    }

    /** 打开登录页、点「扫码登录」、截二维码。线程不安全，全部同步。 */
    public synchronized Started start() throws Exception {
        close();
        Session s = new Session();
        try {
            s.playwright = Playwright.create();
            s.browser = s.playwright.chromium().launch(new BrowserType.LaunchOptions()
                    .setHeadless(true)
                    .setArgs(List.of("--no-sandbox", "--disable-dev-shm-usage")));
            s.context = s.browser.newContext(new Browser.NewContextOptions()
                    .setLocale("zh-CN")
                    .setTimezoneId("Asia/Shanghai")
                    .setViewportSize(1280, 800));
            s.page = s.context.newPage();
            s.page.navigate(LOGIN_URL, new Page.NavigateOptions().setTimeout(30_000));
            s.page.waitForLoadState();

            // 切到扫码页签；不同版本结构略有差异，找不到就认为默认就是扫码
            try {
                s.page.locator("text=扫码登录").first().click(
                        new Locator.ClickOptions().setTimeout(3_000));
            } catch (RuntimeException ignored) {
                log.debug("没找到「扫码登录」页签，按默认布局处理");
            }

            byte[] png = captureQr(s.page);
            session = s;
            log.info("浏览器登录会话已创建 id={} 二维码 {} 字节", s.id, png.length);
            return new Started(s.id, java.util.Base64.getEncoder().encodeToString(png));
        } catch (Exception e) {
            closeQuietly(s);
            throw new Exception("启动浏览器失败：" + e.getMessage(), e);
        }
    }

    private byte[] captureQr(Page page) {
        // 12306 的二维码是 <img id="J-qrImg">，兜底再试几个常见选择器
        String[] selectors = {"#J-qrImg", ".qr-img img", "img.qr", "canvas#qrCode"};
        for (String selector : selectors) {
            try {
                Locator locator = page.locator(selector).first();
                if (locator.count() > 0 && locator.isVisible()) {
                    return locator.screenshot();
                }
            } catch (RuntimeException ignored) {
                // 换下一个选择器
            }
        }
        // 都找不到就整页截图，至少能扫
        return page.screenshot();
    }

    public synchronized Poll poll(String id) {
        if (session == null || !session.id.equals(id)) {
            return new Poll(State.EXPIRED, null, "会话已过期，请重新点「浏览器登录」");
        }
        if (System.currentTimeMillis() - session.startedAt > QR_TTL_MS) {
            close();
            return new Poll(State.EXPIRED, null, "二维码超时，请重新点「浏览器登录」");
        }
        try {
            List<com.microsoft.playwright.options.Cookie> cookies = session.context.cookies();
            boolean hasPassport = cookies.stream()
                    .anyMatch(c -> "_passport_session".equals(c.name));
            if (!hasPassport) {
                return new Poll(State.WAITING, null, "等待扫码");
            }
            // 登录成功：把浏览器里的一切 Cookie 灌进 HTTP 客户端
            List<String> names = new ArrayList<>();
            for (com.microsoft.playwright.options.Cookie c : cookies) {
                cookieStore.put(c.name, c.value, expiryMs(c));
                names.add(c.name);
            }
            String username = "";
            try {
                session.page.navigate("https://kyfw.12306.cn/otn/index/initMy12306Api",
                        new Page.NavigateOptions().setTimeout(15_000));
                String body = session.page.textContent("body");
                username = extractUser(body);
            } catch (RuntimeException e) {
                log.debug("取用户名失败（不影响登录）: {}", e.getMessage());
            }
            log.info("浏览器登录成功，导入 {} 个 Cookie：{}", names.size(), names);
            close();
            return new Poll(State.LOGGED_IN, username, "登录成功，已导入 " + names.size() + " 个 Cookie");
        } catch (RuntimeException e) {
            log.warn("浏览器登录轮询失败", e);
            close();
            return new Poll(State.FAILED, null, "浏览器出错：" + e.getMessage());
        }
    }

    private static long expiryMs(com.microsoft.playwright.options.Cookie cookie) {
        if (cookie.expires == null || cookie.expires <= 0) {
            return System.currentTimeMillis() + 7L * 24 * 3600 * 1000;
        }
        return (long) (cookie.expires * 1000);
    }

    private static String extractUser(String body) {
        if (body == null) {
            return "";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"user_name\"\\s*:\\s*\"([^\"]*)\"").matcher(body);
        return m.find() ? m.group(1) : "";
    }

    public synchronized void close() {
        Session s = session;
        session = null;
        closeQuietly(s);
    }

    private static void closeQuietly(Session s) {
        if (s == null) {
            return;
        }
        try {
            if (s.page != null) s.page.close();
            if (s.context != null) s.context.close();
            if (s.browser != null) s.browser.close();
            if (s.playwright != null) s.playwright.close();
        } catch (RuntimeException e) {
            log.debug("关闭浏览器时出错: {}", e.getMessage());
        }
    }
}
