package com.mawai.wiibsim.util;

/** 分页的起始偏移 */
public final class PageOffset {

    private PageOffset() {}

    /**
     * 第 page 页从第几条开始。page 先夹到 ≥1，乘法用 long 做再封顶到 int。
     * int 直接相乘的话，页码传得极大就溢出成负数，负的 OFFSET 或下标当场报错——
     * 而用它的列表接口都是放行游客的，等于一个匿名 GET 就能刷 500。
     */
    public static int of(int page, int size) {
        long offset = (Math.max(1, page) - 1L) * size;
        return (int) Math.min(offset, Integer.MAX_VALUE);
    }
}
