package com.mawai.wiibagent.agy;

import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 往工作目录写 agy 启动时要读的三个文件。agy 没有"传系统提示词""指定 MCP 配置"的命令行参数，都是从工作目录的 .agents/ 下读：
 * <ul>
 *   <li>agents/&lt;名字&gt;.md：custom agent，正文是系统提示词，tools 是许它用的自带工具</li>
 *   <li>mcp_config.json：本机的 MCP 入口，请求头带这一轮的令牌</li>
 *   <li>hooks.json：每次调模型前打一下本机的钩子入口</li>
 * </ul>
 * 每轮开跑前整份重写：令牌每轮不同，系统提示词也会变。
 */
final class AgyWorkspace {

    /** custom agent 的名字，也是工作目录里那个 agent 文件的名字 */
    static final String AGENT = "wiib-trader";

    /** MCP 服务在 agy 那头的名字：工具在模型那边叫 mcp_wiib_<工具名>，放行规则写 mcp(wiib/*) */
    static final String MCP_SERVER = "wiib";

    /**
     * 钩子里的 curl 最多等几秒。钩子回包前要取插进来的话，取的时候要排账户闸、查账户，慢的时候几十秒。
     * 等不到回包的话 agy 不带这句话照样往下调模型（实测），这句话就丢了，所以给得宽
     */
    private static final int HOOK_CURL_SECONDS = 120;

    private AgyWorkspace() {
    }

    /** @param baseUrl 本进程在本机的地址，如 http://127.0.0.1:8082 */
    static void write(AgyLaunch launch, String baseUrl) throws IOException {
        Path agents = launch.workspace().resolve(".agents");
        Files.createDirectories(agents.resolve("agents"));
        Files.writeString(agents.resolve("agents").resolve(AGENT + ".md"), agentFile(launch));
        Files.writeString(agents.resolve("mcp_config.json"), MAPPER.writeValueAsString(mcpConfig(launch.run(), baseUrl)));
        Files.writeString(agents.resolve("hooks.json"), MAPPER.writeValueAsString(hooks(launch.run(), baseUrl)));
    }

    /** frontmatter 里 name、description 必填；tools 是白名单，空表就只剩 agy 硬带的那一两个，没有跑命令、读写文件的 */
    private static String agentFile(AgyLaunch launch) {
        StringBuilder md = new StringBuilder("---\n")
                .append("name: ").append(AGENT).append('\n')
                .append("description: ").append(AGENT).append('\n');
        if (launch.builtinTools().isEmpty()) {
            md.append("tools: []\n");
        } else {
            md.append("tools:\n");
            launch.builtinTools().forEach(tool -> md.append("  - ").append(tool).append('\n'));
        }
        return md.append("---\n").append(launch.systemPrompt()).append('\n').toString();
    }

    /** 工具都标成 eager：一开始就把定义给模型，不让它先去"发现"工具。同目录上一轮留下的配置也靠这一份盖掉 */
    private static ObjectNode mcpConfig(AgyRun run, String baseUrl) {
        ObjectNode config = MAPPER.createObjectNode();
        ObjectNode servers = config.putObject("mcpServers");
        if (run != null) {
            ObjectNode server = servers.putObject(MCP_SERVER).put("serverUrl", baseUrl + AgyMcpController.PATH);
            server.putObject("headers").put("Authorization", "Bearer " + run.token());
            ObjectNode tools = server.putObject("tools");
            for (ToolDefinition definition : run.toolDefinitions()) {
                tools.putObject(definition.name()).put("eager", true);
            }
        }
        return config;
    }

    /** 钩子只支持命令型：用 curl 把 agy 给的 JSON 原样发过来（stdin 得读掉），回包原样交还给 agy */
    private static ObjectNode hooks(AgyRun run, String baseUrl) {
        ObjectNode hooks = MAPPER.createObjectNode();
        if (run != null) {
            hooks.putObject(MCP_SERVER).putArray("PreInvocation").addObject()
                    .put("type", "command")
                    .put("command", "curl -s -m " + HOOK_CURL_SECONDS + " -X POST -H 'Content-Type: application/json'"
                            + " -H 'Authorization: Bearer " + run.token() + "' --data-binary @- "
                            + baseUrl + AgyHookController.PATH)
                    // agy 自己掐钩子的时限，比 curl 的略宽
                    .put("timeout", HOOK_CURL_SECONDS + 5);
        }
        return hooks;
    }
}
