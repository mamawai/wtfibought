package com.mawai.wiibsim.controller;

import com.mawai.wiibcommon.dto.PaperOrderImport;
import com.mawai.wiibcommon.dto.PaperOrderQuery;
import com.mawai.wiibcommon.dto.PaperOrderRequest;
import com.mawai.wiibcommon.dto.PaperOrderView;
import com.mawai.wiibcommon.util.Result;
import com.mawai.wiibsim.service.PaperOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 纸面单 internal API（AI Trader 的影子单用）：按真单规则成交、不碰任何账户。
 * 鉴权同其他 /internal/**（X-Internal-Token）
 */
@RestController
@RequestMapping("/internal/futures/paper-orders")
@RequiredArgsConstructor
public class InternalPaperOrderController {

    private final PaperOrderService paperOrderService;

    /** 建单，按 clientKey 幂等；按实际成交价复核止损没过的不留单，回 REJECTED 和成交价 */
    @PostMapping
    public Result<PaperOrderView> create(@RequestBody PaperOrderRequest request) {
        return Result.ok(paperOrderService.create(request));
    }

    /** 导入一张老影子单接着实时跟，按 clientKey 幂等；K 线拉不齐整个失败，调用方下次再来 */
    @PostMapping("/import")
    public Result<PaperOrderView> importLegacy(@RequestBody PaperOrderImport request) {
        return Result.ok(paperOrderService.importLegacy(request));
    }

    @PostMapping("/query")
    public Result<List<PaperOrderView>> query(@RequestBody PaperOrderQuery query) {
        return Result.ok(paperOrderService.query(query));
    }
}
