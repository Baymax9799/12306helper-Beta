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
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * 用真实 Chromium 完成 12306 登录。
 *
 * <p>12306 会校验设备指纹（RAIL_DEVICEID，页面 JS 算出来的）和 TLS 指纹，
 * 纯 HTTP 客户端两样都没有，查询会被 302 到 error.html。这里让浏览器把登录走完，
 * 再把 Cookie 交给 HTTP 客户端——之后查询和下单仍然是普通请求，浏览器只在登录那一下用。
 */
public final class BrowserLogin implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(BrowserLogin.class);
    private static final String LOGIN_URL = "https://kyfw.12306.cn/otn/resources/login.html";
    private static final String LOGGED_IN_MARK = "/otn/view/";
    private static final long QR_TTL_MS = 120_000;

    private final PersistentCookieStore cookieStore;

    private Session session;

    public BrowserLogin(PersistentCookieStore cookieStore) {
        this.cookieStore = cookieStore;
    }

    public record Started(String id, String imageBase64, String selector) {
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
                    .setViewportSize(1280, 900));
            s.page = s.context.newPage();
            s.page.navigate(LOGIN_URL, new Page.NavigateOptions().setTimeout(30_000));
            s.page.waitForLoadState();

            try {
                s.page.locator("text=扫码登录").first()
                        .click(new Locator.ClickOptions().setTimeout(3_000));
                s.page.waitForTimeout(800);
            } catch (RuntimeException e) {
                log.debug("没找到「扫码登录」页签，按默认布局处理");
            }

            QrCapture qr = captureQr(s.page);
            session = s;
            log.info("浏览器登录会话 {}：二维码来自 {}（{} 字节）", s.id, qr.selector, qr.png.length);
            return new Started(s.id, Base64.getEncoder().encodeToString(qr.png), qr.selector);
        } catch (Throwable e) {
            // 精简镜像里没有 Playwright 驱动，会抛 NoClassDefFoundError——这里一并接住
            closeQuietly(s);
            throw new Exception("启动浏览器失败：" + e, e);
        }
    }

    private record QrCapture(byte[] png, String selector) {
    }

    /**
     * 拿二维码。优先直接读 <img src="data:image/..."> 的 base64——比截图稳，
     * 不会因为选择器猜错而截成整页。
     */
    private QrCapture captureQr(Page page) {
        Locator images = page.locator("img[src^='data:image']");
        int count = images.count();
        for (int i = 0; i < count; i++) {
            try {
                Locator img = images.nth(i);
                if (!img.isVisible()) {
                    continue;
                }
                String src = img.getAttribute("src");
                if (src == null || src.length() < 2_000 || !src.contains(",")) {
                    continue;
                }
                String base64 = src.substring(src.indexOf(',') + 1);
                byte[] png = Base64.getDecoder().decode(base64);
                if (png.length > 1_000) {
                    return new QrCapture(png, "img[src^=data:image] 第 " + i + " 张");
                }
            } catch (RuntimeException ignored) {
                // 换下一张
            }
        }

        // 退一步：按常见容器截图
        String[] selectors = {"#J-qrImg", ".qr-img img", "img.qr", "canvas#qrCode", ".login-qr"};
        for (String selector : selectors) {
            try {
                Locator locator = page.locator(selector).first();
                if (locator.count() > 0 && locator.isVisible()) {
                    return new QrCapture(locator.screenshot(), selector);
                }
            } catch (RuntimeException ignored) {
                // 换下一个
            }
        }

        // 最后才整页——至少还能扫
        log.warn("没定位到二维码元素，退化为整页截图");
        return new QrCapture(page.screenshot(), "整页截图（兜底）");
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
            String url = session.page.url();
            // 关键：登录成功时页面会跳到 /otn/view/。
            // 不能用 _passport_session 判断——匿名访客也有这个 Cookie。
            if (!url.contains(LOGGED_IN_MARK)) {
                return new Poll(State.WAITING, null, "等待扫码（当前页面仍是登录页）");
            }

            List<com.microsoft.playwright.options.Cookie> cookies = session.context.cookies();
            List<String> names = new ArrayList<>();
            for (com.microsoft.playwright.options.Cookie c : cookies) {
                cookieStore.put(c.name, c.value, expiryMs(c));
                names.add(c.name);
            }
            String username = readUsername(session.page);
            log.info("浏览器登录成功，导入 {} 个 Cookie：{}", names.size(), names);
            close();
            return new Poll(State.LOGGED_IN, username, "登录成功，已导入 " + names.size() + " 个 Cookie");
        } catch (RuntimeException e) {
            log.warn("浏览器登录轮询失败", e);
            close();
            return new Poll(State.FAILED, null, "浏览器出错：" + e.getMessage());
        }
    }

    private String readUsername(Page page) {
        try {
            page.navigate("https://kyfw.12306.cn/otn/index/initMy12306Api",
                    new Page.NavigateOptions().setTimeout(15_000));
            String body = page.textContent("body");
            if (body == null) {
                return "";
            }
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("\"user_name\"\\s*:\\s*\"([^\"]*)\"").matcher(body);
            return m.find() ? m.group(1) : "";
        } catch (RuntimeException e) {
            log.debug("取用户名失败（不影响登录）：{}", e.getMessage());
            return "";
        }
    }

    private static long expiryMs(com.microsoft.playwright.options.Cookie cookie) {
        if (cookie.expires == null || cookie.expires <= 0) {
            return System.currentTimeMillis() + 7L * 24 * 3600 * 1000;
        }
        return (long) (cookie.expires * 1000);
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
            log.debug("关闭浏览器时出错：{}", e.getMessage());
        }
    }
}
