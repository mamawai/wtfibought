package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.BoundedRuns;
import org.apache.catalina.Context;
import org.apache.catalina.startup.Tomcat;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 真跑验收用：起真的 agy，让它对着真的两个入口（MCP、钩子）。入口挂在一个内嵌 Tomcat 上，走的是真的 Spring MVC，
 * 不拉数据库、Redis 这些。只在装了 agy、登录过的服务器上用，本机不跑。
 */
public final class RealAgy implements AutoCloseable {

    @Configuration
    @EnableWebMvc
    static class Mvc {
    }

    private final Tomcat tomcat = new Tomcat();
    private final AgyCli cli;
    private final AgyRunner runner;

    /** @param workspaceRoot 各轮工作目录的根，上级目录里不能有 AGENTS.md / GEMINI.md */
    public RealAgy(Path workspaceRoot) throws Exception {
        AgyRuns runs = new AgyRuns();
        GenericWebApplicationContext mvc = new GenericWebApplicationContext();
        new AnnotatedBeanDefinitionReader(mvc).register(Mvc.class);
        mvc.registerBean(AgyRuns.class, () -> runs);
        mvc.registerBean(AgyMcpController.class);
        mvc.registerBean(AgyHookController.class);

        tomcat.setBaseDir(Files.createTempDirectory("agy-real-tomcat").toString());
        // 端口让系统挑一个空的
        tomcat.setPort(0);
        tomcat.getConnector();
        Context context = tomcat.addContext("", null);
        Tomcat.addServlet(context, "mvc", new DispatcherServlet(mvc)).setLoadOnStartup(1);
        context.addServletMappingDecoded("/", "mvc", false);
        tomcat.start();

        String binary = System.getenv().getOrDefault("WIIB_AGY_BINARY", "agy");
        this.cli = new AgyCli(binary, tomcat.getConnector().getLocalPort());
        this.runner = new AgyRunner(runs, new AgySession(cli), new BoundedRuns(), workspaceRoot.toString());
    }

    public AgyRunner runner() {
        return runner;
    }

    public AgyCli cli() {
        return cli;
    }

    @Override
    public void close() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }
}
