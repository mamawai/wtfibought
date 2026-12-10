package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.entity.AiTrader;

import java.time.Instant;
import java.time.LocalTime;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 唤醒时段（新加坡时间，5 分钟粒度，两端闭区间，可跨午夜）："21:00-08:30"；null=全天。
 * 只管交易类唤醒（例行/警报）；单笔复盘和统一复盘不看它——夜里交易了就该复盘夜里的交易。
 */
public record WakeWindow(int fromMin, int toMin) {

    private static final Pattern FORMAT = Pattern.compile("^(\\d{2}):(\\d{2})-(\\d{2}):(\\d{2})$");
    private static final long DAY_MS = 86_400_000L;

    /**
     * 解析唤醒时间窗口
     */
    public static WakeWindow parse(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        Matcher m = FORMAT.matcher(text.trim());
        if (!m.matches()) {
            throw new IllegalArgumentException("trader.config.window.format");
        }
        int from = minuteOfDay(m.group(1), m.group(2));
        int to = minuteOfDay(m.group(3), m.group(4));
        if (from == to) {
            throw new IllegalArgumentException("trader.config.window.sameEnds");
        }
        return new WakeWindow(from, to);
    }

    private static int minuteOfDay(String hh, String mm) {
        int h = Integer.parseInt(hh);
        int min = Integer.parseInt(mm);
        if (h > 23 || min > 59) {
            throw new IllegalArgumentException("trader.config.window.badTime");
        }
        if (min % 5 != 0) {
            throw new IllegalArgumentException("trader.config.window.minuteStep");
        }
        return h * 60 + min;
    }

    /** 运行时取 trader 的时段，null=全天。存进库的都是写入时校验过的 */
    public static WakeWindow of(AiTrader trader) {
        return parse(trader.getWakeWindow());
    }

    /** 该时刻是否在时段内：换成新加坡时间的"当日第几分钟"再比；跨午夜时段是"两头"的并集 */
    public boolean contains(long epochMs) {
        LocalTime t = Instant.ofEpochMilli(epochMs).atZone(SGT.ZONE).toLocalTime();
        int m = t.getHour() * 60 + t.getMinute();
        return fromMin <= toMin
                ? m >= fromMin && m <= toMin
                : m >= fromMin || m <= toMin;
    }

    /** 从 alignedEpochMs（须已对齐 intervalMs）起、含起点，第一个落在时段内的边界；转一整天都没有 → -1 */
    public long nextBoundaryFrom(long alignedEpochMs, long intervalMs) {
        long t = alignedEpochMs;
        for (long i = 0; i <= DAY_MS / intervalMs; i++, t += intervalMs) {
            if (contains(t)) {
                return t;
            }
        }
        return -1;
    }

    /** 本边界是不是时段内最后一次例行唤醒（下一边界已出时段）——开场白据此提示"接下来要休眠" */
    public boolean isLastBoundary(long boundary, long intervalMs) {
        return contains(boundary) && !contains(boundary + intervalMs);
    }

    public String text() {
        return "%02d:%02d-%02d:%02d".formatted(fromMin / 60, fromMin % 60, toMin / 60, toMin % 60);
    }
}
