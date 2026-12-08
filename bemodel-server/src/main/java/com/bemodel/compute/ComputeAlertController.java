package com.bemodel.compute;
import com.bemodel.common.*;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import java.util.Map;

@RestController @Profile("compute") @RequestMapping("/api/compute/alerts")
final class ComputeAlertController {
    private final ComputeAlertService alerts;
    ComputeAlertController(ComputeAlertService alerts) { this.alerts = alerts; }
    @GetMapping @ComputeAccess(ComputeOperation.ACTION_RESULT_QUERY)
    Result<?> list(@RequestParam(required=false) Integer pageNum, @RequestParam(required=false) Integer pageSize) {
        return Result.ok(alerts.list(PageResult.pageNum(pageNum), PageResult.pageSize(pageSize, 20)));
    }
    @GetMapping("/unread-count") @ComputeAccess(ComputeOperation.ACTION_RESULT_QUERY)
    Result<?> unread() { return Result.ok(Map.of("count", alerts.unread())); }
    @PostMapping("/refresh") @ComputeAccess(ComputeOperation.ALERT_REVIEW)
    Result<?> refresh() { return Result.ok(alerts.refresh()); }
    @PostMapping("/{id}/read") @ComputeAccess(ComputeOperation.ALERT_REVIEW)
    Result<?> read(@PathVariable long id) { alerts.acknowledge(id); return Result.ok(); }
}
