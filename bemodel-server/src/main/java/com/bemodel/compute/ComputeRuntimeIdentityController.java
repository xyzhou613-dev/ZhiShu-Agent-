package com.bemodel.compute;

import com.bemodel.common.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("compute")
@RequestMapping("/api/compute/runtime-identities")
final class ComputeRuntimeIdentityController {
    private final ComputeRuntimeIdentityService identities;
    ComputeRuntimeIdentityController(ComputeRuntimeIdentityService identities) { this.identities=identities; }
    @GetMapping @ComputeAccess(ComputeOperation.RUNTIME_IDENTITY_QUERY)
    Result<?> list(@RequestParam(required=false) String nodeKey,@RequestParam(required=false) String namePrefix,@RequestParam(required=false) Integer pageNum,@RequestParam(required=false) Integer pageSize) {
        return Result.ok(identities.list(nodeKey,namePrefix,PageResult.pageNum(pageNum),Math.min(100,PageResult.pageSize(pageSize,20))));
    }
    @GetMapping("/{id}") @ComputeAccess(ComputeOperation.RUNTIME_IDENTITY_QUERY)
    Result<?> detail(@PathVariable long id) { return Result.ok(identities.detail(id)); }
    @PostMapping("/reports") @ComputeAccess(ComputeOperation.RUNTIME_IDENTITY_WRITE)
    Result<?> record(@RequestBody JsonNode body) { return Result.ok(identities.record(body)); }
    @PostMapping("/{id}/bindings") @ComputeAccess(ComputeOperation.RUNTIME_IDENTITY_WRITE)
    Result<?> bind(@PathVariable long id,@RequestBody JsonNode body) { return Result.ok(identities.bind(id,body)); }
    @PostMapping("/bindings/{id}/close") @ComputeAccess(ComputeOperation.RUNTIME_IDENTITY_WRITE)
    Result<?> close(@PathVariable long id,@RequestBody JsonNode body) { return Result.ok(identities.close(id,body)); }
}
