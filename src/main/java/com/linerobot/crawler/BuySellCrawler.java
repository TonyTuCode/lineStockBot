package com.linerobot.crawler;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;

import com.linerobot.tools.Convertor;
import com.linerobot.tools.RequestSender;
import com.linerobot.vo.StockVO;
import org.apache.commons.lang3.StringUtils;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.stereotype.Component;
import org.springframework.util.CollectionUtils;
import static java.time.format.DateTimeFormatter.BASIC_ISO_DATE;
@Component
public class BuySellCrawler {

	private Convertor convertor;

	private RequestSender requestSender;

	public BuySellCrawler(Convertor convertor, RequestSender requestSender) {
		this.convertor = convertor;
		this.requestSender = requestSender;
	}

	private static final String STOCK_DAILY = "https://www.twse.com.tw/rwd/zh/fund/BFI82U?Date=";

	private static final String FOREIGN_BUY_OVER = "https://www.twse.com.tw/rwd/zh/fund/TWT38U";

	private static final String INV_TRU_BUY_OVER = "https://www.twse.com.tw/rwd/zh/fund/TWT44U";

	private static final String CACHE_ZONE = "Asia/Taipei";

	private static final Duration BUY_OVER_CACHE_TTL = Duration.ofHours(23);
	private static final int BUY_OVER_DAYS = 3;
	private static final int TOP_BUY_OVER_COUNT = 10;
	private static final long TOGETHER_BUY_OVER_TOTAL_THRESHOLD = 100L;

	private final Object buyOverCacheLock = new Object();

	private volatile List<StockVO> foreignBuyOverCache = Collections.emptyList();

	private volatile List<StockVO> invTruBuyOverCache = Collections.emptyList();

	private volatile Instant foreignBuyOverCacheCreatedAt;

	private volatile Instant invTruBuyOverCacheCreatedAt;

	private volatile List<StockVO> foreignSellOverCache = Collections.emptyList();

	private volatile List<StockVO> invTruSellOverCache = Collections.emptyList();

	private volatile Instant foreignSellOverCacheCreatedAt;

	private volatile Instant invTruSellOverCacheCreatedAt;


	/**
	 * get 法人連續買超>3日
	 * @Param juridicalPerson 1:外資 2:投信 3:土洋合力
	 * @return returnMessage
	 */
	public String getBuyOverStockTop(int juridicalPerson) {
		StringBuffer returnMessage = new StringBuffer();
		List<StockVO> comparedList = new ArrayList<>();
		String buyOverSource = "";
		try {
			switch (juridicalPerson) {
				case 1:
					comparedList = this.getForeignBuyOver();
					buyOverSource = "外";
					returnMessage.append("外資3日連續買超前10名:\n");
					break;
				case 2:
					comparedList = this.getInvTruBuyOver();
					buyOverSource = "投";
					returnMessage.append("投信3日連續買超前10名:\n");
					break;
				case 3:
					List<StockVO> foreignList = this.getForeignBuyOver();
					List<StockVO> invTruList = this.getInvTruBuyOver();
					returnMessage.append("外資3日連續買超前10名:\n");
					appendTopBuyOverStockList(returnMessage, foreignList, "外");
					returnMessage.append("\n投信3日連續買超前10名:\n");
					appendTopBuyOverStockList(returnMessage, invTruList, "投");
					returnMessage.append("\n");
					returnMessage.append("土洋合攻3日連續買超前10名:\n");
					appendTogetherBuyOverStock(returnMessage, foreignList, invTruList);
					return returnMessage.toString();
			}

			//將結果印出(只取前10名)
			appendTopBuyOverStockList(returnMessage, comparedList, buyOverSource);

		} catch (Exception e) {
			e.printStackTrace();
		}
		return returnMessage.toString();
	}

	private void appendTopBuyOverStockList(StringBuffer returnMessage, List<StockVO> stockList, String buyOverSource) {
		appendBuyOverStockList(returnMessage,
				stockList.stream().limit(TOP_BUY_OVER_COUNT).collect(java.util.stream.Collectors.toList()),
				buyOverSource);
	}

	//格式化買超輸出
	private String formatBuyOverStock(StockVO stockVO, String buyOverSource) {
		return stockVO.getStockID() + " " + stockVO.getStockName()
				+ " " + buyOverSource + ": " + getBuyOverQty(stockVO) + "張\n";
	}

	private void appendBuyOverStockList(StringBuffer returnMessage, List<StockVO> stockList, String buyOverSource) {
		for (StockVO stockVO : stockList) {
			returnMessage.append(formatBuyOverStock(stockVO, buyOverSource));
		}
	}

	private void appendTogetherBuyOverStock(StringBuffer returnMessage, List<StockVO> foreignList, List<StockVO> invTruList) {
		Map<String, StockVO> invTruMap = new HashMap<>();
		for (StockVO stockVO : invTruList) {
			invTruMap.put(stockVO.getStockID(), stockVO);
		}

		List<StockVO> togetherList = new ArrayList<>();
		for (StockVO foreignStock : foreignList) {
			StockVO invTruStock = invTruMap.get(foreignStock.getStockID());
			if (invTruStock == null
					|| getBuyOverQty(foreignStock) <= TOGETHER_BUY_OVER_TOTAL_THRESHOLD
					|| getBuyOverQty(invTruStock) <= TOGETHER_BUY_OVER_TOTAL_THRESHOLD) {
				continue;
			}

			StockVO togetherStock = new StockVO();
			togetherStock.setStockID(foreignStock.getStockID());
			togetherStock.setStockName(foreignStock.getStockName());
			togetherStock.setBuyOverQty(getBuyOverQty(foreignStock) + getBuyOverQty(invTruStock));
			togetherList.add(togetherStock);
		}

		togetherList.sort(Comparator.comparingLong(this::getBuyOverQty).reversed());
		for (StockVO stockVO : togetherList.stream().limit(TOP_BUY_OVER_COUNT).collect(java.util.stream.Collectors.toList())) {
			StockVO invTruStock = invTruMap.get(stockVO.getStockID());
			returnMessage.append(stockVO.getStockID())
					.append(" ")
					.append(stockVO.getStockName())
					.append(" 外: ")
					.append(getBuyOverQty(foreignList.stream()
							.filter(stock -> stock.getStockID().equals(stockVO.getStockID()))
							.findFirst().orElse(stockVO)))
					.append("張 投: ")
					.append(getBuyOverQty(invTruStock))
					.append("張\n");
		}
	}


	//土洋合殺維持原邏輯：外資與投信賣超清單的交集
	private void appendTogetherSellOverStock(StringBuffer returnMessage, List<StockVO> foreignList, List<StockVO> invTruList) {
		Map<String, StockVO> invTruMap = new HashMap<>();
		for (StockVO stockVO : invTruList) {
			invTruMap.put(stockVO.getStockID(), stockVO);
		}

		for (StockVO foreignStock : foreignList) {
			StockVO invTruStock = invTruMap.get(foreignStock.getStockID());
			if (invTruStock == null) {
				continue;
			}

			returnMessage.append(foreignStock.getStockID())
					.append(" ")
					.append(foreignStock.getStockName())
					.append(" 外: ")
					.append(getBuyOverQty(foreignStock))
					.append("張 投: ")
					.append(getBuyOverQty(invTruStock))
					.append("張\n");
		}
	}

	private Long getBuyOverQty(StockVO stockVO) {
		return stockVO.getBuyOverQty() == null ? 0L : stockVO.getBuyOverQty();
	}

	public void refreshBuyOverCache() throws IOException, InterruptedException {
		List<StockVO> foreignList = getBuyOverByURL(FOREIGN_BUY_OVER);
		List<StockVO> invTruList = getBuyOverByURL(INV_TRU_BUY_OVER);

		synchronized (buyOverCacheLock) {
			Instant createdAt = Instant.now();
			foreignBuyOverCache = toCacheList(foreignList);
			invTruBuyOverCache = toCacheList(invTruList);
			foreignBuyOverCacheCreatedAt = createdAt;
			invTruBuyOverCacheCreatedAt = createdAt;
		}
	}

	public List<StockVO> getForeignBuyOverStocks() throws IOException, InterruptedException {
		return getForeignBuyOver();
	}

	public List<StockVO> getInvTruBuyOverStocks() throws IOException, InterruptedException {
		return getInvTruBuyOver();
	}

	private List<StockVO> getForeignBuyOver() throws IOException, InterruptedException {
		List<StockVO> cachedList = foreignBuyOverCache;
		if (isCacheAvailable(cachedList, foreignBuyOverCacheCreatedAt)) {
			return toReturnList(cachedList);
		}

		List<StockVO> crawledList = getBuyOverByURL(FOREIGN_BUY_OVER);
		synchronized (buyOverCacheLock) {
			foreignBuyOverCache = toCacheList(crawledList);
			foreignBuyOverCacheCreatedAt = Instant.now();
		}
		return toReturnList(crawledList);
	}

	private List<StockVO> getInvTruBuyOver() throws IOException, InterruptedException {
		List<StockVO> cachedList = invTruBuyOverCache;
		if (isCacheAvailable(cachedList, invTruBuyOverCacheCreatedAt)) {
			return toReturnList(cachedList);
		}

		List<StockVO> crawledList = getBuyOverByURL(INV_TRU_BUY_OVER);
		synchronized (buyOverCacheLock) {
			invTruBuyOverCache = toCacheList(crawledList);
			invTruBuyOverCacheCreatedAt = Instant.now();
		}
		return toReturnList(crawledList);
	}

	private boolean isCacheAvailable(List<StockVO> stockList, Instant createdAt) {
		return stockList != null
				&& createdAt != null
				&& createdAt.plus(BUY_OVER_CACHE_TTL).isAfter(Instant.now());
	}

	private List<StockVO> toCacheList(List<StockVO> stockList) {
		if (stockList == null) {
			return Collections.emptyList();
		}
		return Collections.unmodifiableList(new ArrayList<>(stockList));
	}

	private List<StockVO> toReturnList(List<StockVO> stockList) {
		if (stockList == null) {
			return new ArrayList<>();
		}
		return new ArrayList<>(stockList);
	}

	//將拿到買超集合方法獨立
	private List<StockVO> getBuyOverByURL(String restURL) throws IOException, InterruptedException {
		Map<Integer, List<StockVO>> collectStockList = new TreeMap<>();
		Map<String, String> map = new HashMap<>();
		int collectDataDays = 0;
		int minusDay = 0;
		while (collectDataDays < BUY_OVER_DAYS) {
			String dayBack = LocalDate.now().minusDays(minusDay).format(BASIC_ISO_DATE);
			map.put("date", dayBack);
			String response = requestSender.postRequester(restURL, map);
			JSONObject originData = new JSONObject(response);
			if ("OK".equals(originData.getString("stat"))) {
				JSONArray sortedData = originData.getJSONArray("data");
				List<StockVO> stockListByDay = new ArrayList<>();
				//掃描全部個股(不截斷前200筆)，避免漏掉買超張數較少的股票
				for (int i = 0; i < sortedData.length(); i++) {
					String[] eachStockBlock = convertor.getArrayByIdx(sortedData, i);
					long buyOverQty = Long.parseLong(eachStockBlock[eachStockBlock.length - 1].replace(",", ""));
					if (buyOverQty <= 0) {
						continue;
					}
					StockVO vo = new StockVO();
					vo.setStockID(eachStockBlock[1].trim());
					vo.setStockName(eachStockBlock[2].trim());
					vo.setBuyOverQty(buyOverQty / 1000);
					stockListByDay.add(vo);
				}
				collectStockList.put(collectDataDays, stockListByDay);
				collectDataDays++;
			}
			Thread.sleep(500);
			minusDay++;
		}

		List<StockVO> comparedList = new ArrayList<>(collectStockList.get(0));
		for (int i = 1; i < BUY_OVER_DAYS; i++) {
			comparedList.retainAll(collectStockList.get(i));
		}

		Map<String, Long> totalQtyMap = new HashMap<>();
		for (List<StockVO> dailyList : collectStockList.values()) {
			for (StockVO dailyStock : dailyList) {
				totalQtyMap.merge(dailyStock.getStockID(), getBuyOverQty(dailyStock), Long::sum);
			}
		}
		for (StockVO stockVO : comparedList) {
			stockVO.setBuyOverQty(totalQtyMap.getOrDefault(stockVO.getStockID(), 0L));
		}

		//回傳完整的三日連續買超清單(依三日加總由大到小)，前10名只在輸出時截取，
		//否則土洋合攻會變成「外資前10」與「投信前10」的交集而幾乎沒有結果
		comparedList.sort(Comparator.comparingLong(this::getBuyOverQty).reversed());
		return comparedList;
	}


	/**
	 * get 法人連續賣超>3日
	 * @Param juridicalPerson 1:外資 2:投信 3:土洋合殺
	 * @return returnMessage
	 */
	public String getSellOverStockTop(int juridicalPerson) {
		StringBuffer returnMessage = new StringBuffer();
		List<StockVO> comparedList = new ArrayList<>();
		String sellOverSource = "";
		try {
			switch (juridicalPerson) {
				case 1:
					comparedList = this.getForeignSellOver();
					sellOverSource = "外";
					returnMessage.append("外資3日連續賣超股:\n");
					break;
				case 2:
					comparedList = this.getInvTruSellOver();
					sellOverSource = "投";
					returnMessage.append("投信3日連續賣超股:\n");
					break;
				case 3:
					List<StockVO> foreignList = this.getForeignSellOver();
					List<StockVO> invTruList = this.getInvTruSellOver();
					returnMessage.append("外資3日連續賣超股:\n");
					appendBuyOverStockList(returnMessage, foreignList, "外");
					returnMessage.append("\n投信3日連續賣超股:\n");
					appendBuyOverStockList(returnMessage, invTruList, "投");
					returnMessage.append("\n");
					returnMessage.append("土洋合殺3日連續賣超股:\n");
					appendTogetherSellOverStock(returnMessage, foreignList, invTruList);
					return returnMessage.toString();
			}

			//將結果印出
			appendBuyOverStockList(returnMessage, comparedList, sellOverSource);

		} catch (Exception e) {
			e.printStackTrace();
		}
		return returnMessage.toString();
	}

	public void refreshSellOverCache() throws IOException, InterruptedException {
		List<StockVO> foreignList = getSellOverByURL(FOREIGN_BUY_OVER);
		List<StockVO> invTruList = getSellOverByURL(INV_TRU_BUY_OVER);

		synchronized (buyOverCacheLock) {
			Instant createdAt = Instant.now();
			foreignSellOverCache = toCacheList(foreignList);
			invTruSellOverCache = toCacheList(invTruList);
			foreignSellOverCacheCreatedAt = createdAt;
			invTruSellOverCacheCreatedAt = createdAt;
		}
	}

	public List<StockVO> getForeignSellOverStocks() throws IOException, InterruptedException {
		return getForeignSellOver();
	}

	public List<StockVO> getInvTruSellOverStocks() throws IOException, InterruptedException {
		return getInvTruSellOver();
	}

	private List<StockVO> getForeignSellOver() throws IOException, InterruptedException {
		List<StockVO> cachedList = foreignSellOverCache;
		if (isCacheAvailable(cachedList, foreignSellOverCacheCreatedAt)) {
			return toReturnList(cachedList);
		}

		List<StockVO> crawledList = getSellOverByURL(FOREIGN_BUY_OVER);
		synchronized (buyOverCacheLock) {
			foreignSellOverCache = toCacheList(crawledList);
			foreignSellOverCacheCreatedAt = Instant.now();
		}
		return toReturnList(crawledList);
	}

	private List<StockVO> getInvTruSellOver() throws IOException, InterruptedException {
		List<StockVO> cachedList = invTruSellOverCache;
		if (isCacheAvailable(cachedList, invTruSellOverCacheCreatedAt)) {
			return toReturnList(cachedList);
		}

		List<StockVO> crawledList = getSellOverByURL(INV_TRU_BUY_OVER);
		synchronized (buyOverCacheLock) {
			invTruSellOverCache = toCacheList(crawledList);
			invTruSellOverCacheCreatedAt = Instant.now();
		}
		return toReturnList(crawledList);
	}

	//將拿到賣超集合方法獨立
	private List<StockVO> getSellOverByURL(String restURL) throws IOException, InterruptedException {
		Map<Integer,List<StockVO>> collectStockList = new TreeMap<>();
		Map<String, String> map = new HashMap();
		int collectDataDays = 0;
		int minusDay = 0;
		// 當天+往回抓2天賣超股票 TODO 之後改為變數形式
		while (collectDataDays <= 3){
			String dayBack =LocalDate.now().minusDays(minusDay).format(BASIC_ISO_DATE);
			map.put("date", dayBack);
			String response = requestSender.postRequester(restURL, map);
			JSONObject originData = new JSONObject(response);
			//用response裡的"stat":"OK" 分辨是否有拿到資料
			if (("OK").equals(originData.getString("stat"))){
				JSONArray sortedData = originData.getJSONArray("data");
				//證交所資料排序不保證賣超集中於尾端(結尾多為買賣超0之個股)，故掃描全部個股，以最後一欄淨買賣超判斷
				List<StockVO> stockListByDay = new ArrayList<>();
				for (int i = 0 ; i < sortedData.length(); i++){
					StockVO vo = new StockVO();
					String[] eachStockBlock = convertor.getArrayByIdx(originData.getJSONArray("data"),i);
					vo.setStockID(eachStockBlock[1].trim());
					vo.setStockName(eachStockBlock[2].trim());
					Long netQty = Long.valueOf(eachStockBlock[eachStockBlock.length - 1].replace(",", ""));
					//<0時才為賣超，保留負值(賣超張數以負數表示)
					if (netQty < 0){
						vo.setBuyOverQty(netQty/1000);
						stockListByDay.add(vo);
					}
				}
				collectStockList.put(collectDataDays,stockListByDay);
				collectDataDays++;
			}
			Thread.currentThread().sleep(500); //避免請求過於頻繁
			minusDay++;
		}

		//先求出每一天都有賣超（連續賣超）的交集
		List<StockVO> comparedList = new ArrayList<>();
		for (int i = 0; i < collectStockList.size(); i++) {
			if (CollectionUtils.isEmpty(comparedList)){
				comparedList = new ArrayList<>(collectStockList.get(i));
			} else {
				comparedList.retainAll(collectStockList.get(i));
			}
		}

		//將各天同一檔股票的賣超張數加總
		Map<String, Long> totalQtyMap = new HashMap<>();
		for (List<StockVO> dailyList : collectStockList.values()) {
			for (StockVO dailyStock : dailyList) {
				long qty = dailyStock.getBuyOverQty() == null ? 0L : dailyStock.getBuyOverQty();
				totalQtyMap.merge(dailyStock.getStockID(), qty, Long::sum);
			}
		}
		for (StockVO stockVO : comparedList) {
			stockVO.setBuyOverQty(totalQtyMap.getOrDefault(stockVO.getStockID(), 0L));
		}

		//賣超為負值，由小到大排序(負的越多排越前面)
		comparedList.sort(Comparator.comparingLong(
				stockVO -> stockVO.getBuyOverQty() == null ? 0L : stockVO.getBuyOverQty()));

		return comparedList;
	}


	private static final String TAIFEX_FUTURES_INSTITUTIONAL =
			"https://www.taifex.com.tw/cht/3/futContractsDate?queryType=1&goDay=&doQuery=1&dateaddcnt=&commodityId=TXF&queryDate=";

	/**
	 * 三大法人臺股期貨買賣超(來源:期交所)，取得失敗時回傳提示文字，不影響股市日報
	 * @param actualDate 證交所回傳的實際日期(yyyyMMdd)
	 * @param requestDay 使用者查詢日期(yyyyMMdd)
	 */
	String getFuturesInstitutionalText(String actualDate, String requestDay) {
		String dateStr = actualDate != null && actualDate.matches("\\d{8}") ? actualDate : requestDay;
		try {
			LocalDate date = LocalDate.parse(dateStr, BASIC_ISO_DATE);
			String queryDate = date.format(java.time.format.DateTimeFormatter.ofPattern("yyyy/MM/dd"));
			org.jsoup.nodes.Document doc = org.jsoup.Jsoup
					.connect(TAIFEX_FUTURES_INSTITUTIONAL + java.net.URLEncoder.encode(queryDate, "UTF-8"))
					.userAgent("Mozilla/5.0")
					.timeout(15000)
					.get();
			return parseFuturesInstitutional(doc);
		} catch (Exception e) {
			e.printStackTrace();
			return "三大法人臺股期貨: 查詢失敗";
		}
	}

	private static final String TPEX_INSTITUTIONAL =
			"https://www.tpex.org.tw/www/zh-tw/insti/summary?type=Daily&response=json&date=";

	/**
	 * 上櫃三大法人買賣超(來源:櫃買中心)，取得失敗時回傳提示文字，不影響上市日報
	 * @param actualDate 證交所回傳的實際日期(yyyyMMdd)
	 * @param requestDay 使用者查詢日期(yyyyMMdd)
	 */
	String getTpexInstitutionalText(String actualDate, String requestDay) {
		String title = "【上櫃】";
		String dateStr = actualDate != null && actualDate.matches("\\d{8}") ? actualDate : requestDay;
		try {
			LocalDate date = LocalDate.parse(dateStr, BASIC_ISO_DATE);
			String queryDate = date.format(java.time.format.DateTimeFormatter.ofPattern("yyyy/MM/dd"));
			String body = requestSender.getRequester(
					TPEX_INSTITUTIONAL + java.net.URLEncoder.encode(queryDate, "UTF-8"));
			if (body == null || body.isEmpty()) {
				return title + "\n查無資料";
			}
			JSONObject root = new JSONObject(body);
			JSONArray tables = root.optJSONArray("tables");
			if (!"ok".equalsIgnoreCase(root.optString("stat")) || tables == null || tables.length() == 0) {
				return title + "\n查無資料";
			}
			JSONArray data = tables.getJSONObject(0).optJSONArray("data");
			Map<String, BigDecimal> amounts = new HashMap<>();
			for (int i = 0; data != null && i < data.length(); i++) {
				JSONArray row = data.getJSONArray(i);
				//單位名稱可能含全形空白與「*」，統一清掉再比對
				String name = row.getString(0).replace("\u3000", "").replace("*", "").trim();
				amounts.put(name, convertor.convertStr2CalculatedVal(row.getString(3)));
			}
			BigDecimal foreign = amounts.get("外資及陸資(不含自營商)");
			BigDecimal invTru = amounts.get("投信");
			BigDecimal dealer = amounts.get("自營商合計");
			BigDecimal total = amounts.get("三大法人合計");
			if (foreign == null || invTru == null || dealer == null || total == null) {
				return title + "\n查無資料";
			}
			return title
					+ "\n外資買賣超(億): " + foreign
					+ "\n投信買賣超(億): " + invTru
					+ "\n自營商買賣超(億): " + dealer
					+ "\n合計(億): " + total;
		} catch (Exception e) {
			e.printStackTrace();
			return title + "\n查詢失敗";
		}
	}

	/** 解析期交所三大法人期貨頁面(獨立出來方便單元測試) */
	String parseFuturesInstitutional(org.jsoup.nodes.Document doc) {
		try {
			//表格欄位(身份別之後): 交易多方口數,金額,空方口數,金額,淨額口數,金額,未平倉多方口數,金額,空方口數,金額,淨額口數,金額
			Map<String, String[]> rows = new LinkedHashMap<>();
			for (org.jsoup.nodes.Element tr : doc.select("tr")) {
				List<String> cells = new ArrayList<>();
				for (org.jsoup.nodes.Element td : tr.select("> td, > th")) {
					cells.add(td.text().trim());
				}
				if (cells.contains("期貨小計")) {
					break; //只取臺股期貨明細
				}
				for (int i = 0; i < cells.size(); i++) {
					String identity = cells.get(i);
					if (("自營商".equals(identity) || "投信".equals(identity) || "外資".equals(identity))
							&& cells.size() - i - 1 >= 12 && !rows.containsKey(identity)) {
						rows.put(identity, cells.subList(i + 1, i + 13).toArray(new String[0]));
						break;
					}
				}
			}
			if (rows.size() < 3) {
				return "三大法人臺股期貨: 查無資料";
			}

			StringBuilder sb = new StringBuilder("三大法人臺股期貨(口)");
			sb.append("\n").append("當日買賣超 / 未平倉淨額");
			for (String identity : new String[]{"外資", "投信", "自營商"}) {
				String[] v = rows.get(identity);
				sb.append("\n").append(identity).append(": ").append(v[4]).append(" / ").append(v[10]);
			}
			return sb.toString();
		} catch (Exception e) {
			e.printStackTrace();
			return "三大法人臺股期貨: 查詢失敗";
		}
	}

	/**
	 * get 三大法人買賣超
	 * @param day
	 * @return returnMessage
	*/
	public String getBuySellOver (String day) {
		String returnMessage = "";
		day = StringUtils.isBlank(day) ? LocalDate.now().format(BASIC_ISO_DATE) : day;
		RequestSender requestSender = new RequestSender();
		try {
				String response = requestSender.getRequester(STOCK_DAILY+day);
				//實際取到的日期
				String actualDate = new JSONObject("{\"responseData\":" + response + "}")
					.getJSONObject("responseData").getString("date");
				//拚成JSON資料
				JSONArray dataJArr = new JSONObject("{\"responseData\":" + response + "}")
						.getJSONObject("responseData")
						.getJSONArray("data");
				//自營商
				BigDecimal dealer = new BigDecimal(0);
				//投信
				BigDecimal invTru = new BigDecimal(0);
				//外資
				BigDecimal foreign = new BigDecimal(0);
				//合計
				BigDecimal total = new BigDecimal(0);

				for (int i = 0 ; i <= 5 ; i++){
					BigDecimal amount = convertor.convertStr2CalculatedVal(convertor.getArrayByIdx(dataJArr, i)[3]);
					if (i == 0 || i == 1) {
						dealer = dealer.add(amount);
					} else if (i == 2) {
						invTru = invTru.add(amount);
					} else if (i == 3) {
						foreign = foreign.add(amount);
					} else if (i == 5) {
						total = total.add(amount);
					}
				}

				StringBuilder messageCombine = new StringBuilder();
				messageCombine.append(actualDate+"籌碼日報");
				messageCombine.append("\n【上市】");
				messageCombine.append("\n外資買賣超(億): " + foreign);
				messageCombine.append("\n投信買賣超(億): " + invTru);
				messageCombine.append("\n自營商買賣超(億): " + dealer);
				messageCombine.append("\n合計(億): " + total);
				messageCombine.append("\n\n").append(getTpexInstitutionalText(actualDate, day));
				messageCombine.append("\n\n").append(getFuturesInstitutionalText(actualDate, day));
				returnMessage = messageCombine.toString();

		}catch (Exception e){
			returnMessage = "查無該日資料，請重新確認";
			e.printStackTrace();
		}
		return returnMessage;
	}

}
