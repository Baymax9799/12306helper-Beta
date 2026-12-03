package com.jactil.tickethelper.app;

import com.jactil.tickethelper.core.config.AppPaths;
import com.jactil.tickethelper.web.App;
import com.jactil.tickethelper.web.AppContext;
import io.javalin.Javalin;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * 进程入口。只负责读环境变量、启动 HTTP、注册优雅停机。
 */
public final class Main {

    private static final Logger log = LoggerFactory.getLogger(Main.class);

    private Main() {
    }

    public static void main(String[] args) {
        int port = readPort();
        AppPaths paths = AppPaths.fromEnv();
        log.info("数据目录：{}", paths.dataDir());

        // sqlite-jdbc 会把本地库解压到 tmpdir 再加载。容器里 /tmp 常被挂成 noexec，
        // 解压到数据盘更稳，也避免宿主机的临时目录权限问题。
        Path sqliteTmp = paths.dataDir().resolve("tmp");
        try {
            java.nio.file.Files.createDirectories(sqliteTmp);
        } catch (java.io.IOException e) {
            log.warn("创建 sqlite 临时目录失败，回退默认：{}", e.getMessage());
        }
        System.setProperty("org.sqlite.tmpdir", sqliteTmp.toString());

        // 先确认日志目录能写，写不了就降级到只输出控制台，
        // 避免 logback 初始化失败让整个进程起不来
        prepareLogDir(paths);

        AppContext ctx = AppContext.boot(paths);
        Javalin app = App.create(ctx).start("0.0.0.0", port);
        log.info("12306Helper 已启动，监听 http://0.0.0.0:{}", port);

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("收到停止信号，正在关闭…");
            app.stop();
            ctx.close();
            log.info("已停止。");
        }, "shutdown-hook"));
    }

    /**
     * 日志目录优先用环境变量 LOG_DIR，否则用数据目录下的 logs。
     * 目录建不出来或不可写时，把 LOG_DIR 指向一个确实可写的位置，
     * 实在没有就关掉文件日志。
     */
    private static void prepareLogDir(AppPaths paths) {
        String configured = System.getenv("LOG_DIR");
        Path candidate = (configured == null || configured.isBlank())
                ? paths.logs()
                : Path.of(configured);
        try {
            java.nio.file.Files.createDirectories(candidate);
            if (!java.nio.file.Files.isWritable(candidate)) {
                throw new java.io.IOException("目录不可写");
            }
            System.setProperty("LOG_DIR", candidate.toString());
        } catch (Exception e) {
            log.warn("日志目录 {} 不可写（{}），改为只输出到控制台", candidate, e.getMessage());
            // 关掉文件日志，只留控制台，保证进程能起来
            System.setProperty("LOG_FILE", "off");
            System.setProperty("LOG_DIR", System.getProperty("java.io.tmpdir"));
        }
    }

    static int readPort() {
        String raw = System.getenv("PORT");
        if (raw == null || raw.isBlank()) {
            return 28080;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("PORT 必须是整数，当前值：" + raw, e);
        }
    }
}
