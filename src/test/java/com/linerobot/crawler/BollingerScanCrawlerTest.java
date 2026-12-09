package com.linerobot.crawler;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import com.linerobot.tools.RequestSender;
import org.junit.jupiter.api.Test;

/**
 * 真的呼叫證交所/櫃買中心 API 的布林盤整掃描測試(需連網)。
 * 首次執行要抓約60個交易日x2個市場的全市場行情，間隔0.5秒，約需1~2分鐘。
 */
class BollingerScanCrawlerTest {

    private final BollingerScanCrawler crawler = new BollingerScanCrawler(new RequestSender());

//    @Test
    void scanWithLiveApiPrintsMatchedStocks() throws Exception {
        BollingerScanCrawler.ScanResult result = crawler.scan();

        System.out.println("============================================================");
        System.out.println("LINE bbscan 回覆內容(線上資料):");
        System.out.println(crawler.format(result));

        // 5426 振發: 列出每個條件是否通過，方便對照
        BollingerScanCrawler.Candidate zhenfa = result.all.get("5426");
        System.out.println("---------- 5426 振發 (資料日 " + result.dataDate + ") ----------");
        if (zhenfa == null) {
            System.out.println("5426 資料不足或不在分析範圍");
        } else {
            System.out.println(zhenfa);
            List<String> failed = zhenfa.failedConditions();
            System.out.println(failed.isEmpty() ? "符合全部條件" : "未通過: " + failed);
        }
        System.out.println("============================================================");

        // 資料日應為最近的交易日
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Taipei"));
        assertThat(result.dataDate).isBetween(today.minusDays(10), today);
        // 範圍內要有足夠多的股票，才代表全市場資料有抓到
        assertThat(result.analyzedCount).isGreaterThan(300);
        // 每一檔結果都必須真的符合條件
        for (BollingerScanCrawler.Candidate c : result.matches) {
            assertThat(c.bandwidth).as(c.code + " 帶寬").isLessThan(BollingerScanCrawler.MAX_BANDWIDTH);
            assertThat(c.close).as(c.code + " 收盤>=月線").isGreaterThanOrEqualTo(c.ma20);
            assertThat(c.close).as(c.code + " 收盤<=上軌(含容許)")
                    .isLessThanOrEqualTo(c.upper * (1 + BollingerScanCrawler.UPPER_TOLERANCE));
            assertThat(c.capital).as(c.code + " 股本").isGreaterThanOrEqualTo(BollingerScanCrawler.MIN_CAPITAL);
            assertThat(c.position60).as(c.code + " 60日位階").isLessThanOrEqualTo(BollingerScanCrawler.MAX_POSITION);
            assertThat(c.code).as("只含一般股票(不含ETF)").matches("[1-9]\\d{3}");
        }
    }
}
