package com.bemodel.compute;

import com.bemodel.common.Result;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("compute")
@RequestMapping("/api/compute/trace")
final class ComputeTraceController {
    private final ComputeTraceService traces;
    ComputeTraceController(ComputeTraceService traces) { this.traces = traces; }
    @GetMapping("/requests/{id}")
    @ComputeAccess(ComputeOperation.REQUEST_QUERY)
    Result<?> request(@PathVariable long id) { return Result.ok(traces.request(id)); }
}
