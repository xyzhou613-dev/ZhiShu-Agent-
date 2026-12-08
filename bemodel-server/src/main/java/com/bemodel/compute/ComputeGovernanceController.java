package com.bemodel.compute;
import com.bemodel.common.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController @Profile("compute") @RequestMapping("/api/compute/governance")
final class ComputeGovernanceController {
    private final ComputeGovernanceService governance;
    ComputeGovernanceController(ComputeGovernanceService governance) { this.governance = governance; }
    @GetMapping("/issues") @ComputeAccess(ComputeOperation.EVIDENCE_QUERY)
    Result<?> list(@RequestParam(required=false) Integer pageNum, @RequestParam(required=false) Integer pageSize) {
        return Result.ok(governance.list(PageResult.pageNum(pageNum), PageResult.pageSize(pageSize, 20)));
    }
    @PostMapping("/scan") @ComputeAccess(ComputeOperation.GOVERNANCE_SCAN)
    Result<?> scan(@RequestBody JsonNode body) { return Result.ok(governance.scan(body)); }
    @PostMapping("/issues/{id}/verify") @ComputeAccess(ComputeOperation.GOVERNANCE_SCAN)
    Result<?> verify(@PathVariable long id) { return Result.ok(governance.verify(id)); }
}
