package com.mawai.wiibagent.toolkit;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibquant.market.service.FundFlowService;
import com.mawai.wiibquant.market.service.FundFlowService.EtfFlows;
import com.mawai.wiibquant.market.service.FundFlowService.Stablecoins;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 资金流工具（chat 主 agent 和 trader 唤醒都挂）：BTC 现货 ETF 每日净流入 + 美元稳定币市值增减，取 FundFlowService 缓存的那份。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FundFlowToolkit {

    private final FundFlowService fundFlows;

    @Tool(name = "fund_flows")
    @Text(zh = """
            资金面快照，两段，都是日频数据，金额单位百万美元（Musd）：
            - btcSpotEtf：美国 BTC 现货 ETF（TFTC 整理自发行商披露）。updatedThrough 数据截止的交易日；daily 最近 10 个交易日每天净流入；
              cumulativeNetFlowMusd 2024 年 1 月上市以来累计净流入；totalNetAssetsMusd 总净资产；latestPerEtfMusd 最近一天各基金净流入，
              键是基金代码（IBIT、FBTC、GBTC…；其中 "BTC" 是灰度的 Bitcoin Mini Trust，不是比特币本身）。
              只含 BTC 的 ETF，不含 ETH ETF 的数据。
            - stablecoins：DefiLlama 的美元稳定币流通市值。total 全部美元稳定币合计，usdt / usdc 各自；每个给 mcapMusd 当前市值、
              change7dMusd / change30dMusd 相对 7 天前 / 30 天前流通量的增减（正为增、负为减）。
              fetchedAt 是这份取到的时刻（新加坡时间；取不到新的时会给一天以内的旧数据，那时就是旧的那一刻）。
            哪段没取到就列在 unavailable 里。attribution 是 ETF 数据的出处。""",
          en = """
            Money-flow snapshot, two parts, both daily data (amounts in millions of USD, "Musd"):
            - btcSpotEtf: US spot Bitcoin ETFs (TFTC, compiled from issuer disclosures). updatedThrough = the
              last session in the data; daily = net inflow per session for the last 10 sessions (negative = net
              outflow); cumulativeNetFlowMusd = net inflow since the January 2024 launch; totalNetAssetsMusd =
              total net assets; latestPerEtfMusd = the last session's net inflow per fund, keyed by fund ticker
              (IBIT, FBTC, GBTC, ...; "BTC" there is the Grayscale Bitcoin Mini Trust, not bitcoin itself).
              Bitcoin ETFs only; ETH ETF flows are not included.
            - stablecoins: USD-pegged stablecoin circulating supply (DefiLlama). total = all USD stablecoins,
              usdt / usdc each: mcapMusd = current supply, change7dMusd / change30dMusd = change in supply vs 7 / 30
              days ago (positive = up, negative = down). fetchedAt = when this was
              fetched (UTC+8; when a fresh one can't be fetched, data up to a day old is given and this is then its time).
            A part that could not be fetched is listed in `unavailable`. attribution is the ETF data's
            source line.""")
    public String fundFlows() {
        EtfFlows etf = fundFlows.etfFlows();
        Stablecoins stables = fundFlows.stablecoins();
        log.info("[FundFlowTool] fund_flows etf={} stablecoins={}", etf != null, stables != null);
        ObjectNode out = MAPPER.createObjectNode();
        if (etf == null && stables == null) {
            out.put("available", false);
            out.put("reason", "fund flow data unavailable");
            return MAPPER.writeValueAsString(out);
        }
        out.put("available", true);
        out.put("timezone", "UTC+8");
        out.put("now", SGT.format(System.currentTimeMillis()));
        List<String> unavailable = new ArrayList<>();
        if (etf == null) {
            unavailable.add("btcSpotEtf");
        } else {
            out.set("btcSpotEtf", MAPPER.valueToTree(etf));
        }
        if (stables == null) {
            unavailable.add("stablecoins");
        } else {
            ObjectNode s = MAPPER.valueToTree(stables);
            // 这份是什么时候取到的：兜了旧数据时是旧的那一刻
            s.put("fetchedAt", SGT.format(stables.fetchedAt()));
            out.set("stablecoins", s);
        }
        if (!unavailable.isEmpty()) {
            out.set("unavailable", MAPPER.valueToTree(unavailable));
        }
        return MAPPER.writeValueAsString(out);
    }
}
