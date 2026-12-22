package com.mawai.wiibagent.toolkit;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * 库里不带时区的时间列（仓位的开平时间、created_at 这类）和毫秒互换：这些列按本机时区写进去，也按本机时区读回来。
 * 给人看的时刻怎么成文在 {@link SGT}。
 */
public final class DbTime {

    private DbTime() {
    }

    /** 没有值按 0 */
    public static long msOf(LocalDateTime t) {
        return t == null ? 0 : t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    /** 毫秒换成列里的写法，拿去和这类列比大小 */
    public static LocalDateTime localOf(long ms) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault());
    }
}
