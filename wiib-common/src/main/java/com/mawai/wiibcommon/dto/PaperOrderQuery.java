package com.mawai.wiibcommon.dto;

import java.util.List;

/** 按 id 或幂等键批量查纸面单，两样都可以给 */
public record PaperOrderQuery(List<Long> ids, List<String> clientKeys) {
}
