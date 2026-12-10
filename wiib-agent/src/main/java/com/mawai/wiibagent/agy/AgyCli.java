package com.mawai.wiibagent.agy;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

/**
 * 起官方的 agy（headless，stream-json 进出）。只做这几件事：写工作目录的配置、在那个目录里起进程、接上它的 stdin/stdout；
 * 另外能问它一句认哪些模型名。
 * 登录凭据在哪、是什么，这里不知道也不碰：进程自己读它自己的数据目录。
 */
@Component
public class AgyCli {

    /** MCP 工具默认要人点同意，headless 下没人点，不放行的话工具一被调这一段就空着结束。每次运行自己带这一条，不改全局设置文件 */
    private static final String ALLOW_MCP = "{\"permissions\":{\"allow\":[\"mcp(" + AgyWorkspace.MCP_SERVER + "/*)\"]}}";

    /** stderr 落在工作目录的这个文件里，每轮盖掉上一轮的 */
    private static final String STDERR_FILE = "agy-stderr.log";

    /** 传给 agy 的环境变量：找得到命令（钩子要起 curl）、找得到它自己的数据目录（登录状态在那里） */
    private static final Set<String> PASSED_ENV = Set.of("PATH", "HOME");

    /** 问模型清单最多等这么久，实测正常不到 2 秒 */
    private static final int MODELS_TIMEOUT_SECONDS = 15;

    /** 历史会话留最近这么久的，再早的清掉 */
    private static final String CONVERSATIONS_KEPT = "3d";
    private static final int CLEAN_TIMEOUT_SECONDS = 60;

    private final String binary;
    /** 本进程在本机的地址，agy 的 MCP 和钩子打回这里 */
    private final String baseUrl;

    public AgyCli(@Value("${WIIB_AGY_BINARY:agy}") String binary, @Value("${server.port}") int port) {
        this.binary = binary;
        this.baseUrl = "http://127.0.0.1:" + port;
    }

    /** 起一个 agy 进程。只有这个包里调得到：外面要跑 agy 都得走 {@link AgySession} */
    AgyProcess start(AgyLaunch launch) throws IOException {
        AgyWorkspace.write(launch, baseUrl);
        List<String> arguments = new ArrayList<>(List.of("--agent", AgyWorkspace.AGENT, "--model", launch.model(),
                "--input-format", "stream-json", "--output-format", "stream-json",
                // 提示词里的文字不会被当成斜杠命令
                "--disable-slash-commands"));
        if (launch.run() != null) {
            arguments.add("--settings");
            arguments.add(ALLOW_MCP);
        }
        Path stderr = launch.workspace().resolve(STDERR_FILE);
        Process process = agy(arguments)
                .directory(launch.workspace().toFile())
                .redirectError(stderr.toFile())
                .start();
        return new Running(process, stderr);
    }

    /**
     * agy 认的一个模型。
     *
     * @param name  起进程时传给 --model 的名字，自带思考档位，如 gemini-4-neon-high
     * @param label 给人看的名字，如 Gemini 4 Neon (High)
     */
    public record Model(String name, String label) {
    }

    /**
     * agy 现在认哪些模型：现跑一次官方的 `agy models` 列出来。不调模型、不耗额度，实测登录后不到 2 秒。
     * 没登录（实测 0.4 秒就退，退出码 1）、起不来都抛，原因是 agy 自己报的原文；到点没答完也抛。
     */
    public List<Model> models() throws IOException {
        Process process = agy(List.of("models")).redirectErrorStream(true).start();
        // 连不上谷歌时它会一直停在取清单那一步
        awaitExit(process, MODELS_TIMEOUT_SECONDS);
        // 清单只有一千多字节，装得进管道，退出之后再读不会卡住它
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.exitValue() != 0) {
            throw new IOException(output.strip());
        }
        return parseModels(output);
    }

    /**
     * 清掉 agy 自己存的、几天前的历史会话（官方的 `agy conversations clean`）。每轮都是新会话，不清只增不减。
     * 只动它数据目录里的会话记录，不碰登录状态。
     */
    void cleanConversations() throws IOException {
        Process process = agy(List.of("conversations", "clean", "--older-than", CONVERSATIONS_KEPT, "--yes"))
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        awaitExit(process, CLEAN_TIMEOUT_SECONDS);
        if (process.exitValue() != 0) {
            throw new IOException("exit " + process.exitValue());
        }
    }

    /** 等一条一问一答的 agy 命令退出；到点还没退就杀掉、抛出去 */
    private static void awaitExit(Process process, int seconds) throws IOException {
        // 这类命令不读输入，关掉
        process.getOutputStream().close();
        try {
            process.onExit().orTimeout(seconds, TimeUnit.SECONDS).join();
        } catch (CompletionException _) {
            process.destroyForcibly();
            throw new IOException("no reply in " + seconds + "s");
        }
    }

    /** 一行一个：模型名、制表符、给人看的名字。别的行（开头那句 Fetching available models...）不是 */
    static List<Model> parseModels(String output) {
        return output.lines().filter(line -> line.contains("\t"))
                .map(line -> line.split("\t", 2))
                .map(parts -> new Model(parts[0], parts[1])).toList();
    }

    /** 一条 agy 命令，还没起 */
    ProcessBuilder agy(List<String> arguments) {
        List<String> command = new ArrayList<>(arguments.size() + 1);
        command.add(binary);
        command.addAll(arguments);
        ProcessBuilder builder = new ProcessBuilder(command);
        // 本进程的环境变量里有库密码、内部令牌这些，它用不着，只把这几项传下去
        builder.environment().keySet().retainAll(PASSED_ENV);
        // 不让它自己更新：几个进程同时启动会抢更新的锁；版本跟着镜像走
        builder.environment().put("AGY_CLI_DISABLE_AUTO_UPDATE", "true");
        return builder;
    }

    private static final class Running implements AgyProcess {

        private final Process process;
        private final Path stderr;
        private final BufferedWriter stdin;
        private final BufferedReader stdout;

        Running(Process process, Path stderr) {
            this.process = process;
            this.stderr = stderr;
            this.stdin = process.outputWriter(StandardCharsets.UTF_8);
            this.stdout = process.inputReader(StandardCharsets.UTF_8);
        }

        @Override
        public void writeLine(String line) throws IOException {
            stdin.write(line);
            stdin.write('\n');
            stdin.flush();
        }

        @Override
        public String readLine() throws IOException {
            return stdout.readLine();
        }

        @Override
        public void closeInput() throws IOException {
            stdin.close();
        }

        @Override
        public int waitFor() throws InterruptedException {
            return process.waitFor();
        }

        @Override
        public String stderr() throws IOException {
            return Files.readString(stderr);
        }

        /** SIGTERM：实测 agy 0.1 秒多就退，不留子进程 */
        @Override
        public void kill() {
            process.destroy();
        }
    }
}
