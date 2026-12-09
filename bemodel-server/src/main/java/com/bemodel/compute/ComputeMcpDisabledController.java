package com.bemodel.compute;

import com.bemodel.common.Result;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Keep the default-off endpoint explicit rather than relying on the application's static-resource fallback. */
@RestController
@Profile("compute")
@ConditionalOnProperty(name = "compute.mcp.enabled", havingValue = "false", matchIfMissing = true)
@ComputeAccess(ComputeOperation.MCP_QUERY)
final class ComputeMcpDisabledController {
    @RequestMapping("/api/compute/mcp")
    ResponseEntity<?> disabled() {
        return ResponseEntity.status(404).body(Result.error("算力 MCP 未启用"));
    }
}
