package com.bemodel.compute;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.*;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.*;

import java.io.IOException;
import java.util.*;

/** Optional compute-only MCP transport. The original unauthenticated medical /mcp stays isolated. */
@Configuration
@Profile("compute")
@ConditionalOnProperty(name = "compute.mcp.enabled", havingValue = "true")
class ComputeMcpConfig {
    @Bean
    HttpServletStatelessServerTransport computeMcpTransport() {
        return HttpServletStatelessServerTransport.builder().messageEndpoint("/api/compute/mcp").maxRequestSize(8192)
                .contextExtractor(request -> McpTransportContext.create(Map.of(ComputeMcpTools.IDENTITY,
                        request.getAttribute(ComputeMcpTools.IDENTITY))))
                .build();
    }

    @Bean(destroyMethod = "close")
    McpStatelessSyncServer computeMcpServer(HttpServletStatelessServerTransport computeMcpTransport, ComputeMcpTools tools) {
        return McpServer.sync(computeMcpTransport).serverInfo("zhishu-compute-mcp", "1.0.0")
                .capabilities(ServerCapabilities.builder().tools(false).build())
                .tools(tools.specifications()).build();
    }

    // The raw SDK transport is also a Servlet. Suppress Boot's implicit registration so only the guarded URL exists.
    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> computeMcpRawTransportRegistration(
            HttpServletStatelessServerTransport computeMcpTransport) {
        var registration = new ServletRegistrationBean<>(computeMcpTransport);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    ServletRegistrationBean<Gateway> computeMcpServlet(HttpServletStatelessServerTransport computeMcpTransport,
            McpStatelessSyncServer computeMcpServer, ComputeMcpTools tools, ObjectMapper json,
            @Value("${compute.mcp.allowed-origins:http://127.0.0.1:5175,http://localhost:5175}") List<String> origins) {
        var registration = new ServletRegistrationBean<>(new Gateway(computeMcpTransport, tools, json, Set.copyOf(origins)), "/api/compute/mcp");
        registration.setName("computeMcpServlet"); registration.setAsyncSupported(true);
        return registration;
    }

    /** Servlet endpoints bypass MVC interceptors; this gateway enforces the same declared operation explicitly. */
    @ComputeAccess(ComputeOperation.MCP_QUERY)
    static final class Gateway extends HttpServlet {
        private final HttpServletStatelessServerTransport transport;
        private final ComputeMcpTools tools;
        private final ObjectMapper json;
        private final Set<String> origins;
        Gateway(HttpServletStatelessServerTransport transport, ComputeMcpTools tools, ObjectMapper json, Set<String> origins) {
            this.transport = transport; this.tools = tools; this.json = json; this.origins = origins;
        }
        @Override protected void service(HttpServletRequest request, HttpServletResponse response) throws ServletException, IOException {
            var identity = ComputeMcpTools.currentIdentity();
            var operation = Gateway.class.getAnnotation(ComputeAccess.class).value();
            String origin = request.getHeader("Origin");
            try {
                if (!identity.allows(operation) || origin != null && !origins.contains(origin)) {
                    tools.audit(identity, "MCP_TRANSPORT", request.getMethod(), "DENIED");
                    reject(response, 403, "算力 MCP 权限或 Origin 校验未通过"); return;
                }
                tools.audit(identity, "MCP_TRANSPORT", request.getMethod(), "ACCEPTED");
            } catch (RuntimeException e) { reject(response, 503, "算力 MCP 审计不可用"); return; }
            request.setAttribute(ComputeMcpTools.IDENTITY, identity);
            transport.service(request, response);
        }
        private void reject(HttpServletResponse response, int status, String message) throws IOException {
            response.setStatus(status); response.setContentType("application/json"); response.setCharacterEncoding("UTF-8");
            response.getWriter().write(json.writeValueAsString(Map.of("code", status, "msg", message)));
        }
    }
}
