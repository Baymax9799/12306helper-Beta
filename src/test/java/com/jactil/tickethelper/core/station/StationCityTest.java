package com.jactil.tickethelper.core.station;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 同城车站分组：广州站、广州东、广州南、广州北 都属于「广州」。 */
class StationCityTest {

    private static final String JS = "var station_names ='"
            + "@gzh|广州|GZQ|guangzhou|gz|1|0401|广州|||"
            + "@gzd|广州东|GGQ|guangzhoudong|gzd|2|0401|广州|||"
            + "@gzq|广州南|IZQ|guangzhounan|gzq|3|0401|广州|||"
            + "@gzb|广州北|GBQ|guangzhoubei|gzb|4|0401|广州|||"
            + "@nzh|南京|NJH|nanjing|nj|5|0357|南京|||"
            + "@njh|南京南|NKH|nanjingnan|njh|6|0357|南京|||"
            + "@szb|深圳北|IOQ|shenzhenbei|szb|7|0401|深圳|||';";

    private StationRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new StationRegistry();
        registry.loadFromJs(JS);
    }

    @Test
    void cityNameReturnsAllStationsOfThatCity() {
        List<StationRegistry.Station> gz = registry.cityStations("广州");

        assertEquals(4, gz.size(), "广州应有 4 个站：" + gz);
        assertTrue(gz.stream().anyMatch(s -> s.name().equals("广州南")));
        assertTrue(gz.stream().anyMatch(s -> s.name().equals("广州东")));
    }

    @Test
    void stationNameAlsoResolvesToItsCity() {
        List<StationRegistry.Station> fromStation = registry.cityStations("广州南");

        assertEquals(4, fromStation.size(), "传车站名应返回同城全部车站");
    }

    @Test
    void differentCitiesAreSeparated() {
        assertEquals(2, registry.cityStations("南京").size());
        assertEquals(1, registry.cityStations("深圳").size());
        assertTrue(registry.cityStations("不存在的城市").isEmpty());
    }

    @Test
    void bundledDataProducesCityGroups() {
        StationRegistry bundled = new StationRegistry();
        bundled.loadBundled();

        List<StationRegistry.Station> gz = bundled.cityStations("广州");
        assertTrue(gz.size() >= 3, "内置站点库里广州应有多个站，实际 " + gz.size());
        assertTrue(registry.cities().contains("广州"));
    }
}
