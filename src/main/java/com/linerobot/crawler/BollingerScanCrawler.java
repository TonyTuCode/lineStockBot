package com.linerobot.crawler;

import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;

import java.io.IOException;
import java.net.URLEncoder;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.linerobot.tools.RequestSender;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 布林通道盤整股掃描。
 * 條件: 底部盤整 + 布林帶寬(上軌/下軌-1) < 10% + 股價在20日均線與上軌之間(或剛觸碰上軌)。
 * 範圍: 上市+上櫃一般股票(排除ETF、權證、債券ETF、特別股、DR)，股本10億以上，20日均量500張以上。
 */
@Component
public class BollingerScanCrawler {

    private static final String ZONE = "Asia/Taipei";

    private static final String TWSE_DAILY =
            "https://www.twse.com.tw/rwd/zh/afterTrading/MI_INDEX?type=ALLBUT0999&response=json&date=";

    private static final String TPEX_DAILY =
            "https://www.tpex.org.tw/www/zh-tw/afterTrading/otc?type=EW&response=json&date=";

    private static final String TWSE_COMPANY = "https://openapi.twse.com.tw/v1/opendata/t187ap03_L";

    private static final String TPEX_COMPANY = "https://www.tpex.org.tw/openapi/v1/mopsfin_t187ap03_O";

    /** 一般股票代號: 4碼數字且不以0開頭(0050等為ETF) */
    private static final Pattern STOCK_CODE = Pattern.compile("^[1-9]\\d{3}$");

    static final int BB_PERIOD = 20;

    /** 判斷「底部」所看的天數 */
    static final int POSITION_DAYS = 60;

    /** 帶寬 = 上軌/下軌 - 1，需小於此值 */
    static final double MAX_BANDWIDTH = 0.10;

    /** 近20日(最高-最低)/最低 需小於此值，代表橫盤 */
    static final double MAX_RANGE_20D = 0.15;

    /** 收盤在近60日高低區間的位置(0=最低,1=最高)需小於此值，代表位階偏低 */
    static final double MAX_POSITION = 1.0 / 3;

    /** 收盤可高出上軌的容許比例，用來涵蓋「剛觸碰上軌」 */
    static final double UPPER_TOLERANCE = 0.02;

    /** 股本10億 */
    static final long MIN_CAPITAL = 1_000_000_000L;

    /** 20日均量500張(=500,000股) */
    static final long MIN_AVG_VOLUME_SHARES = 500_000L;

    private static final int MAX_OUTPUT = 30;

    private static final long REQUEST_INTERVAL_MS = 500;

    private static final Duration RESULT_TTL = Duration.ofHours(12);

    private static final Duration CAPITAL_TTL = Duration.ofHours(24);

    private final RequestSender requestSender;

    /** 每日全市場行情快取: 日期 -> (股票代號 -> 日K) */
    private final Map<LocalDate, Map<String, DayBar>> dayCache = new ConcurrentHashMap<>();

    /** 已確認為休市的平日 */
    private final Set<LocalDate> nonTradingDays = ConcurrentHashMap.newKeySet();

    private volatile Map<String, Long> capitalCache;

    private volatile Instant capitalCachedAt;

    private volatile ScanResult cachedResult;

    private volatile Instant cachedAt;

    private final AtomicBoolean refreshing = new AtomicBoolean(false);

    public BollingerScanCrawler(RequestSender requestSender) {
        this.requestSender = requestSender;
    }

    // ============================== 對外介面 ==============================

    /** LINE 指令用: 優先回傳快取，沒有快取時背景計算並提示稍後再查 */
    public String getScanText() {
        ScanResult result = cachedResult;
        Instant at = cachedAt;
        boolean fresh = result != null && at != null && at.plus(RESULT_TTL).isAfter(Instant.now());
        if (fresh) {
            return format(result);
        }
        CompletableFuture.runAsync(this::refresh);
        if (result != null) {
            return format(result) + "\n(資料更新中，稍後再查可取得最新結果)";
        }
        return "布林盤整掃描資料準備中，首次約需1~2分鐘，請稍後再輸入 bbscan";
    }

    /** 每個交易日收盤資料公布後預先計算 */
    @Scheduled(cron = "0 0 19 * * MON-FRI", zone = ZONE)
    public void refreshBySchedule() {
        refresh();
    }

    public void refresh() {
        if (!refreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            ScanResult result = scan();
            cachedResult = result;
            cachedAt = Instant.now();
        } catch (Exception e) {
            e.printStackTrace();
        } finally {
            refreshing.set(false);
        }
    }

    /** 同步執行完整掃描(會呼叫證交所/櫃買中心API) */
    public ScanResult scan() throws IOException, InterruptedException {
        Map<String, Long> capital = loadCapital();
        if (capital.isEmpty()) {
            throw new IOException("無法取得公司股本資料");
        }
        List<LocalDate> days = loadTradingDays();
        if (days.size() < BB_PERIOD) {
            throw new IOException("可用交易日不足" + BB_PERIOD + "天: " + days.size());
        }

        Map<String, Candidate> all = new LinkedHashMap<>();
        Map<String, DayBar> latestBars = dayCache.get(days.get(0));
        for (Map.Entry<String, DayBar> entry : latestBars.entrySet()) {
            Candidate candidate = analyze(entry.getKey(), entry.getValue().name, days, capital);
            if (candidate != null) {
                all.put(candidate.code, candidate);
            }
        }

        List<Candidate> matches = all.values().stream()
                .filter(c -> c.failedConditions().isEmpty())
                .sorted(Comparator.comparingDouble((Candidate c) -> c.bandwidth))
                .collect(Collectors.toList());
        //分析範圍: 股本與成交量門檻通過者
        int universe = (int) all.values().stream()
                .filter(c -> c.capital >= MIN_CAPITAL && c.avgVolume20 >= MIN_AVG_VOLUME_SHARES)
                .count();
        return new ScanResult(days.get(0), universe, matches, all);
    }

    // ============================== 計算 ==============================

    /** days: 由新到舊的交易日。資料不足以計算布林者回傳 null */
    private Candidate analyze(String code, String name, List<LocalDate> days, Map<String, Long> capital) {
        double[] closes = new double[BB_PERIOD];
        double maxHigh20 = Double.NEGATIVE_INFINITY;
        double minLow20 = Double.POSITIVE_INFINITY;
        long volumeSum = 0;
        DayBar latest = null;
        for (int i = 0; i < BB_PERIOD; i++) {
            DayBar bar = dayCache.get(days.get(BB_PERIOD - 1 - i)).get(code);
            if (bar == null) {
                return null;
            }
            closes[i] = bar.close;
            maxHigh20 = Math.max(maxHigh20, bar.high);
            minLow20 = Math.min(minLow20, bar.low);
            volumeSum += bar.volume;
            latest = bar;
        }

        double highest = Double.NEGATIVE_INFINITY;
        double lowest = Double.POSITIVE_INFINITY;
        int count = 0;
        for (int i = 0; i < Math.min(POSITION_DAYS, days.size()); i++) {
            DayBar bar = dayCache.get(days.get(i)).get(code);
            if (bar != null) {
                highest = Math.max(highest, bar.high);
                lowest = Math.min(lowest, bar.low);
                count++;
            }
        }
        if (count < POSITION_DAYS * 2 / 3) {
            return null;
        }

        double ma = 0;
        for (double close : closes) {
            ma += close;
        }
        ma /= BB_PERIOD;
        double variance = 0;
        for (double close : closes) {
            variance += (close - ma) * (close - ma);
        }
        double std = Math.sqrt(variance / BB_PERIOD);
        double upper = ma + 2 * std;
        double lower = ma - 2 * std;
        if (lower <= 0 || highest <= lowest) {
            return null;
        }

        Candidate c = new Candidate();
        c.code = code;
        c.name = name;
        c.close = latest.close;
        c.high = latest.high;
        c.ma20 = ma;
        c.upper = upper;
        c.lower = lower;
        c.bandwidth = upper / lower - 1;
        c.position60 = (latest.close - lowest) / (highest - lowest);
        c.range20 = (maxHigh20 - minLow20) / minLow20;
        c.avgVolume20 = volumeSum / BB_PERIOD;
        c.capital = capital.getOrDefault(code, 0L);
        return c;
    }

    // ============================== 資料載入 ==============================

    /** 由新到舊取得最近 POSITION_DAYS 個交易日(只抓快取沒有的日期) */
    private List<LocalDate> loadTradingDays() throws InterruptedException {
        LocalDate today = LocalDate.now(ZoneId.of(ZONE));
        List<LocalDate> tradingDays = new ArrayList<>();
        LocalDate date = today;
        for (int guard = 0; tradingDays.size() < POSITION_DAYS && guard < 150; guard++, date = date.minusDays(1)) {
            if (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) {
                continue;
            }
            Map<String, DayBar> bars = dayCache.get(date);
            if (bars == null && !nonTradingDays.contains(date)) {
                bars = fetchDayWithRetry(date);
                if (bars != null) {
                    if (!bars.isEmpty()) {
                        dayCache.put(date, bars);
                    } else if (date.isBefore(today)) {
                        nonTradingDays.add(date);
                    }
                }
            }
            if (bars != null && !bars.isEmpty()) {
                tradingDays.add(date);
            }
        }
        dayCache.keySet().retainAll(tradingDays);
        return tradingDays;
    }

    private Map<String, DayBar> fetchDayWithRetry(LocalDate date) throws InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            Map<String, DayBar> bars = fetchDay(date);
            if (bars != null) {
                return bars;
            }
            Thread.sleep(2000);
        }
        System.err.println("[BollingerScan] 取得行情失敗，略過 " + date);
        return null;
    }

    /** 任一市場請求失敗回傳 null；休市(兩市場皆無資料)回傳空 Map */
    private Map<String, DayBar> fetchDay(LocalDate date) throws InterruptedException {
        Thread.sleep(REQUEST_INTERVAL_MS);
        Map<String, DayBar> twse = fetchTwse(date);
        Thread.sleep(REQUEST_INTERVAL_MS);
        Map<String, DayBar> tpex = fetchTpex(date);
        if (twse == null || tpex == null) {
            return null;
        }
        Map<String, DayBar> merged = new HashMap<>(twse);
        tpex.forEach(merged::putIfAbsent);
        return merged;
    }

    private Map<String, DayBar> fetchTwse(LocalDate date) {
        try {
            String body = requestSender.getRequester(TWSE_DAILY + date.format(BASIC_ISO_DATE));
            if (body == null || body.isEmpty()) {
                return null;
            }
            JSONObject root = new JSONObject(body);
            Map<String, DayBar> result = new HashMap<>();
            if (!"OK".equals(root.optString("stat"))) {
                return result;
            }
            JSONArray tables = root.optJSONArray("tables");
            for (int t = 0; tables != null && t < tables.length(); t++) {
                JSONObject table = tables.getJSONObject(t);
                if (!table.optString("title").contains("每日收盤行情") || !table.has("data")) {
                    continue;
                }
                Map<String, Integer> idx = fieldIndex(table.getJSONArray("fields"));
                parseRows(table.getJSONArray("data"), idx, "證券代號", "證券名稱", "成交股數", "最高價", "最低價", "收盤價", result);
            }
            return result;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private Map<String, DayBar> fetchTpex(LocalDate date) {
        try {
            String query = URLEncoder.encode(date.format(DateTimeFormatter.ofPattern("yyyy/MM/dd")), "UTF-8");
            String body = requestSender.getRequester(TPEX_DAILY + query);
            if (body == null || body.isEmpty()) {
                return null;
            }
            JSONObject root = new JSONObject(body);
            Map<String, DayBar> result = new HashMap<>();
            JSONArray tables = root.optJSONArray("tables");
            if (tables == null || tables.length() == 0) {
                return result;
            }
            JSONObject table = tables.getJSONObject(0);
            if (!table.has("data") || !table.has("fields")) {
                return result;
            }
            Map<String, Integer> idx = fieldIndex(table.getJSONArray("fields"));
            parseRows(table.getJSONArray("data"), idx, "代號", "名稱", "成交股數", "最高", "最低", "收盤", result);
            return result;
        } catch (IOException | JSONException e) {
            return null;
        }
    }

    private Map<String, Integer> fieldIndex(JSONArray fields) {
        Map<String, Integer> idx = new HashMap<>();
        for (int i = 0; i < fields.length(); i++) {
            idx.putIfAbsent(fields.getString(i).replace("<br>", "").trim(), i);
        }
        return idx;
    }

    private void parseRows(JSONArray data, Map<String, Integer> idx, String codeKey, String nameKey, String volumeKey,
                           String highKey, String lowKey, String closeKey, Map<String, DayBar> out) {
        Integer iCode = idx.get(codeKey);
        Integer iName = idx.get(nameKey);
        Integer iVolume = idx.get(volumeKey);
        Integer iHigh = idx.get(highKey);
        Integer iLow = idx.get(lowKey);
        Integer iClose = idx.get(closeKey);
        if (iCode == null || iName == null || iVolume == null || iHigh == null || iLow == null || iClose == null) {
            return;
        }
        for (int i = 0; i < data.length(); i++) {
            JSONArray row = data.getJSONArray(i);
            String code = row.getString(iCode).trim();
            String name = row.getString(iName).trim();
            if (!STOCK_CODE.matcher(code).matches() || name.contains("-DR")) {
                continue;
            }
            double close = parseNumber(row.getString(iClose));
            if (Double.isNaN(close) || close <= 0) {
                continue; //當日無成交
            }
            double high = parseNumber(row.getString(iHigh));
            double low = parseNumber(row.getString(iLow));
            DayBar bar = new DayBar();
            bar.name = name;
            bar.close = close;
            bar.high = Double.isNaN(high) ? close : high;
            bar.low = Double.isNaN(low) ? close : low;
            double volume = parseNumber(row.getString(iVolume));
            bar.volume = Double.isNaN(volume) ? 0L : (long) volume;
            out.put(code, bar);
        }
    }

    private double parseNumber(String text) {
        String cleaned = text.replace(",", "").trim();
        if (cleaned.isEmpty() || cleaned.startsWith("-")) {
            return Double.NaN; //"--"代表當日無成交
        }
        try {
            return Double.parseDouble(cleaned);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    /** 公司實收資本額(股本) */
    private Map<String, Long> loadCapital() throws IOException {
        Map<String, Long> cached = capitalCache;
        if (cached != null && capitalCachedAt != null && capitalCachedAt.plus(CAPITAL_TTL).isAfter(Instant.now())) {
            return cached;
        }
        Map<String, Long> result = new HashMap<>();
        readCapital(TWSE_COMPANY, "公司代號", "實收資本額", result);
        readCapital(TPEX_COMPANY, "SecuritiesCompanyCode", "Paidin.Capital.NTDollars", result);
        if (!result.isEmpty()) {
            capitalCache = result;
            capitalCachedAt = Instant.now();
        }
        return result;
    }

    private void readCapital(String url, String codeKey, String capitalKey, Map<String, Long> out) throws IOException {
        String body = requestSender.getRequester(url);
        if (body == null || body.isEmpty()) {
            return;
        }
        JSONArray array = new JSONArray(body);
        for (int i = 0; i < array.length(); i++) {
            JSONObject obj = array.getJSONObject(i);
            String code = obj.optString(codeKey).trim();
            String capital = obj.optString(capitalKey).replace(",", "").trim();
            if (code.isEmpty() || capital.isEmpty()) {
                continue;
            }
            try {
                out.put(code, Long.parseLong(capital));
            } catch (NumberFormatException ignored) {
                //略過格式異常資料
            }
        }
    }

    // ============================== 輸出 ==============================

    String format(ScanResult result) {
        StringBuilder sb = new StringBuilder();
        sb.append("布林盤整股掃描 (資料日 ")
                .append(result.dataDate.format(DateTimeFormatter.ofPattern("yyyy/MM/dd"))).append(")\n");
        sb.append("條件: 底部盤整、帶寬<10%、收盤在月線與上軌之間(或剛觸碰上軌)\n");
        sb.append("範圍: 股本10億以上、20日均量500張以上，共分析").append(result.analyzedCount).append("檔\n");
        sb.append("符合 ").append(result.matches.size()).append(" 檔");
        if (result.matches.size() > MAX_OUTPUT) {
            sb.append("，依帶寬由小到大顯示前").append(MAX_OUTPUT).append("檔");
        }
        sb.append("\n");
        for (Candidate c : result.matches.stream().limit(MAX_OUTPUT).collect(Collectors.toList())) {
            sb.append(c.code).append(" ").append(c.name)
                    .append(" 收").append(String.format("%.2f", c.close))
                    .append(" 帶寬").append(String.format("%.1f%%", c.bandwidth * 100))
                    .append(" 位階").append(String.format("%.0f%%", c.position60 * 100))
                    .append("\n");
        }
        if (result.matches.isEmpty()) {
            sb.append("目前沒有符合條件的股票\n");
        }
        return sb.toString();
    }

    // ============================== 資料結構 ==============================

    static class DayBar {
        String name;
        double high;
        double low;
        double close;
        long volume;
    }

    public static class Candidate {
        public String code;
        public String name;
        public double close;
        public double high;
        public double ma20;
        public double upper;
        public double lower;
        /** 上軌/下軌-1 */
        public double bandwidth;
        /** 收盤在近60日高低區間的位置 0~1 */
        public double position60;
        /** 近20日(最高-最低)/最低 */
        public double range20;
        /** 20日均量(股) */
        public long avgVolume20;
        /** 股本(元) */
        public long capital;

        /** 回傳未通過的條件說明；空清單代表全部通過 */
        public List<String> failedConditions() {
            List<String> failed = new ArrayList<>();
            if (capital < MIN_CAPITAL) {
                failed.add("股本不足10億");
            }
            if (avgVolume20 < MIN_AVG_VOLUME_SHARES) {
                failed.add("20日均量不足500張");
            }
            if (bandwidth >= MAX_BANDWIDTH) {
                failed.add("帶寬>=10%");
            }
            if (close < ma20 || close > upper * (1 + UPPER_TOLERANCE)) {
                failed.add("收盤不在月線與上軌之間");
            }
            if (range20 > MAX_RANGE_20D) {
                failed.add("近20日振幅>15%(非橫盤)");
            }
            if (position60 > MAX_POSITION) {
                failed.add("60日位階不在下1/3");
            }
            return failed;
        }

        @Override
        public String toString() {
            return String.format("%s %s 收%.2f 月線%.2f 上軌%.2f 下軌%.2f 帶寬%.1f%% 60日位階%.0f%% 20日振幅%.1f%% 均量%d張 股本%.1f億",
                    code, name, close, ma20, upper, lower, bandwidth * 100, position60 * 100, range20 * 100,
                    avgVolume20 / 1000, capital / 100000000.0);
        }
    }

    public static class ScanResult {
        public final LocalDate dataDate;
        public final int analyzedCount;
        public final List<Candidate> matches;
        /** 所有有足夠資料的個股(含未通過條件者)，方便檢視單一股票 */
        public final Map<String, Candidate> all;

        ScanResult(LocalDate dataDate, int analyzedCount, List<Candidate> matches, Map<String, Candidate> all) {
            this.dataDate = dataDate;
            this.analyzedCount = analyzedCount;
            this.matches = matches;
            this.all = all;
        }
    }
}
