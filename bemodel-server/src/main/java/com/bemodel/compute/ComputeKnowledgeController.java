package com.bemodel.compute;

import com.bemodel.common.Result;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

@RestController
@Profile("compute")
@RequestMapping("/api/compute/knowledge")
@ComputeAccess(ComputeOperation.KNOWLEDGE_QUERY)
final class ComputeKnowledgeController {
    private final ComputeKnowledgeService knowledge;
    ComputeKnowledgeController(ComputeKnowledgeService knowledge) { this.knowledge = knowledge; }

    @GetMapping
    Result<?> search(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String category) {
        return Result.ok(knowledge.search(q, category));
    }

    @GetMapping("/{id}")
    Result<?> detail(@PathVariable String id) { return Result.ok(knowledge.detail(id)); }
}
