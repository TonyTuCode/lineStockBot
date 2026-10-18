package com.linerobot.crawler;

import static org.assertj.core.api.Assertions.assertThat;

import com.linerobot.tools.Convertor;
import com.linerobot.tools.RequestSender;
import org.junit.jupiter.api.Test;

class BuySellCrawlerTest {

    private final BuySellCrawler buySellCrawler = new BuySellCrawler(new Convertor(), new RequestSender());

//    @Test
    void getBuyOverStockTopForeignBuyCallsRemoteAndPrintsResult() {
        String result = buySellCrawler.getBuyOverStockTop(1);

        printResult("case 1: foreign buy", result);
        assertThat(result).isNotBlank();
    }

//    @Test
    void getBuyOverStockTopInvestmentTrustBuyCallsRemoteAndPrintsResult() {
        String result = buySellCrawler.getBuyOverStockTop(2);

        printResult("case 2: investment trust buy", result);
        assertThat(result).isNotBlank();
    }

//    @Test
    void getBuyOverStockTopForeignAndInvestmentTrustBuyCallsRemoteAndPrintsResult() {
        String result = buySellCrawler.getBuyOverStockTop(3);

        printResult("case 3: foreign and investment trust buy", result);
        assertThat(result).isNotBlank();
    }

//    @Test
    void getSellOverStockTopForeignSellCallsRemoteAndPrintsResult() {
        String result = buySellCrawler.getSellOverStockTop(1);

        printResult("case 1: foreign sell", result);
        assertThat(result).isNotBlank();
    }

//    @Test
    void getSellOverStockTopInvestmentTrustSellCallsRemoteAndPrintsResult() {
        String result = buySellCrawler.getSellOverStockTop(2);

        printResult("case 2: investment trust sell", result);
        assertThat(result).isNotBlank();
    }

//    @Test
    void getSellOverStockTopForeignAndInvestmentTrustSellCallsRemoteAndPrintsResult() {
        String result = buySellCrawler.getSellOverStockTop(3);

        printResult("case 3: foreign and investment trust sell", result);
        assertThat(result).isNotBlank();
    }

    //真的呼叫證交所 + 期交所 API，印出 LINE 上 DAY 指令的實際回覆。
    //從今天往回找，遇到假日/尚未公布就換前一天，直到取得最近一個交易日的資料
//    @Test
    void printLatestDayReportFromLiveApi() {
        String report = null;
        for (int back = 0; back < 10 && report == null; back++) {
            String day = java.time.LocalDate.now().minusDays(back)
                    .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
            String result = buySellCrawler.getBuySellOver(day);
            if (result.contains("籌碼日報")) {
                report = result;
            }
        }

        printResult("LINE DAY report (live data)", report);
        assertThat(report).as("近10天內應至少取得一個交易日的日報").isNotNull();
        assertThat(report).contains("外資買賣超(億)");
        assertThat(report).contains("三大法人臺股期貨(口)");
        assertThat(report).contains("外資:").contains("投信:").contains("自營商:");
    }

    private void printResult(String title, String result) {
        System.out.println("============================================================");
        System.out.println(title);
        System.out.println(result);
        System.out.println("============================================================");
    }
}
