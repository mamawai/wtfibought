package com.mawai.wiibagent.agy;

import java.io.IOException;

/**
 * 一个在跑的 agy 进程，按行收发（stream-json：stdin 一行一段话，stdout 一行一个事件）。
 * 真的那个在 {@link AgyCli}；单测里换成喂录好输出的假进程。
 */
interface AgyProcess {

    /** 往 stdin 写一行 */
    void writeLine(String line) throws IOException;

    /** 读 stdout 的下一行；输出断了（进程没了）返回 null */
    String readLine() throws IOException;

    /** 关 stdin：没有下一段了，agy 自己退出 */
    void closeInput() throws IOException;

    /** 等它退出，返回退出码 */
    int waitFor() throws InterruptedException;

    /** 它往 stderr 写的东西 */
    String stderr() throws IOException;

    /** 杀掉；已经退出的什么都不做 */
    void kill();
}
