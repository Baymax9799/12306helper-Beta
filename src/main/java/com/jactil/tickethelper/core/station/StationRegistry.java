package com.jactil.tickethelper.core.station;

import com.jactil.tickethelper.core.client.TicketClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 站点库。数据来自 12306 的 station_name.js：
 * {@code var station_names ='@bjb|北京北|VAP|beijingbei|bjb|0|0357|...@...'}
 * 字段：0 简拼、1 中文名、2 三字码、3 全拼、4 首字母、5 序号、6 城市代码。
 */
public final class StationRegistry {

    private static final Logger log = LoggerFactory.getLogger(StationRegistry.class);
    public static final String SOURCE_URL = "https://kyfw.12306.cn/otn/resources/js/framework/station_name.js";

    public record Station(String code, String name, String pinyin, String city) {
        /** 北京西 → 北京；用于「同城车站」分组。 */
        public String cityName() {
            return city == null || city.isBlank() ? name : city;
        }
    }

    private final Map<String, String> nameToCode = new LinkedHashMap<>();
    private final Map<String, String> codeToName = new LinkedHashMap<>();
    private final List<Station> all = new ArrayList<>();
    /** 城市名 → 该城市的车站，顺序按站点库原顺序。 */
    private final Map<String, List<Station>> cityToStations = new LinkedHashMap<>();

    public int size() {
        return all.size();
    }

    public void loadFromJs(String js) {
        if (js == null || js.isBlank()) {
            return;
        }
        String payload = js;
        int start = js.indexOf('\'');
        int end = js.lastIndexOf('\'');
        if (start >= 0 && end > start) {
            payload = js.substring(start + 1, end);
        }
        List<Station> parsed = new ArrayList<>();
        for (String chunk : payload.split("@")) {
            String[] f = chunk.split("\\|", -1);
            if (f.length < 3) {
                continue;
            }
            String name = f[1].trim();
            String code = f[2].trim();
            String pinyin = f.length > 3 ? f[3].trim() : "";
            // 第 8 段是所属城市（「北京南」填的「北京」），用来做同城分组
            String city = f.length > 7 ? f[7].trim() : "";
            if (name.isEmpty() || code.length() != 3) {
                continue;
            }
            parsed.add(new Station(code, name, pinyin, city));
        }
        if (parsed.isEmpty()) {
            log.warn("站点库解析结果为空，保留旧缓存");
            return;
        }
        synchronized (this) {
            nameToCode.clear();
            codeToName.clear();
            all.clear();
            cityToStations.clear();
            for (Station s : parsed) {
                nameToCode.put(s.name(), s.code());
                codeToName.putIfAbsent(s.code(), s.name());
                all.add(s);
                // 同城分组：北京南 / 北京西 都归到「北京」下，供查询时一次性带上
                cityToStations.computeIfAbsent(s.cityName(), k -> new ArrayList<>()).add(s);
            }
        }
        log.info("站点库已加载：{} 个车站，{} 个城市", parsed.size(), cityToStations.size());
    }

    /**
     * 某个城市下的车站（不含自身之外的推断）。
     * 传城市名「广州」返回 广州、广州东、广州南、广州北；传车站名也按它所属城市返回。
     */
    public synchronized List<Station> cityStations(String cityOrStation) {
        if (cityOrStation == null || cityOrStation.isBlank()) {
            return List.of();
        }
        String key = cityOrStation.trim();
        String code = nameToCode.get(key);
        if (code != null) {
            for (Station s : all) {
                if (s.code().equals(code)) {
                    return cityToStations.getOrDefault(s.cityName(), List.of(s));
                }
            }
        }
        List<Station> direct = cityToStations.get(key);
        if (direct != null) {
            return direct;
        }
        return List.of();
    }

    /** 所有城市名（去重、保持站点库顺序），供前端城市一览。 */
    public synchronized List<String> cities() {
        return new ArrayList<>(cityToStations.keySet());
    }

    /**
     * 站点库跟随镜像走，不联网。
     *
     * <p>之前启动时去 12306 拉 station_name.js，未登录状态下会被判异常流量，
     * 反倒把服务状态搞脏。现在内置一份快照（classpath:stations.txt），
     * 需要更新时由 maintainer 重新生成，用户端零请求。
     */
    public void loadBundled() {
        try (java.io.InputStream in = StationRegistry.class.getResourceAsStream("/stations.txt")) {
            if (in == null) {
                log.warn("没有内置站点库，车站搜索和查询会失败");
                return;
            }
            loadFromJs(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("读取内置站点库失败：{}", e.getMessage());
        }
    }

    /** 仅用于手动更新内置数据时联网拉取。 */
    public void refresh(TicketClient client) {
        try {
            loadFromJs(client.get(SOURCE_URL));
        } catch (IOException e) {
            log.warn("刷新站点库失败，继续用旧缓存：{}", e.getMessage());
        }
    }

    public Optional<String> codeOf(String name) {
        synchronized (this) {
            return Optional.ofNullable(nameToCode.get(name));
        }
    }

    public String nameOf(String code) {
        synchronized (this) {
            return codeToName.getOrDefault(code, code);
        }
    }

    public boolean knows(String code) {
        synchronized (this) {
            return codeToName.containsKey(code);
        }
    }

    /** 按中文名或拼音前缀搜索，中文名精确匹配优先。 */
    public List<Station> search(String query, int limit) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        String q = query.trim();
        String lower = q.toLowerCase(Locale.ROOT);
        List<Station> exact = new ArrayList<>();
        List<Station> prefix = new ArrayList<>();
        synchronized (this) {
            for (Station s : all) {
                if (s.name().equals(q) || s.code().equalsIgnoreCase(q)) {
                    exact.add(s);
                } else if (s.name().startsWith(q)
                        || s.pinyin().toLowerCase(Locale.ROOT).startsWith(lower)
                        || s.code().toLowerCase(Locale.ROOT).startsWith(lower)) {
                    prefix.add(s);
                }
            }
        }
        List<Station> out = new ArrayList<>(exact);
        for (Station s : prefix) {
            if (out.size() >= limit) {
                break;
            }
            out.add(s);
        }
        return out.size() > limit ? out.subList(0, limit) : out;
    }
}
