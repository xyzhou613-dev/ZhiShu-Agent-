package com.bemodel.compute;

import com.bemodel.common.BizException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.*;

/** Reviewed, versioned documentation only. Never indexes live ledgers, audit logs or medical knowledge. */
@Service
@Profile("compute")
final class ComputeKnowledgeService {
    record Source(String title, String version, String locator) {}
    record Section(String title, String text) {}
    record Article(String id, String title, String category, String documentVersion, String policyVersion,
                   String updatedAt, String owner, List<String> tags, List<Source> sources, List<Section> sections) {}
    record Catalog(String version, List<Article> articles) {}
    record Search(String version, String scope, String applicability, List<String> excludedData,
                  List<Article> articles, boolean authorizesExecution) {}

    private final Catalog catalog;

    ComputeKnowledgeService(ObjectMapper json) throws IOException {
        try (var input = new ClassPathResource("compute/knowledge-v1.json").getInputStream()) {
            catalog = json.readValue(input, Catalog.class);
        }
        var ids = new HashSet<String>();
        for (var article : catalog.articles()) {
            if (!ids.add(article.id()) || article.sources().isEmpty() || article.sections().isEmpty()
                    || article.documentVersion().isBlank() || article.policyVersion().isBlank()) {
                throw new IllegalStateException("算力知识缺少出处、内容、版本或编号重复");
            }
        }
    }

    Search search(String query, String category) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String type = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
        if (q.length() > 200) throw new BizException("知识检索词不能超过 200 个字符");
        if (!type.isEmpty() && !Set.of("RULE", "RECOVERY", "TROUBLESHOOTING", "BOUNDARY").contains(type)) {
            throw new BizException("未知算力知识分类");
        }
        var articles = catalog.articles().stream()
                .filter(a -> type.isEmpty() || type.equals(a.category()))
                .filter(a -> q.isEmpty() || matches(a, q))
                .toList();
        return new Search(catalog.version(), "COMPUTE_DOCUMENTATION_ONLY",
                "适用 A800 v0.7 模拟流程；文档版本不是生效规则版本。历史决策须按追溯中的固定规则快照解释。",
                List.of("医疗知识", "账号操作日志", "个人明细", "启动命令与凭据", "原始动作回执", "实时资源事实"),
                articles, false);
    }

    Article detail(String id) {
        return catalog.articles().stream().filter(a -> a.id().equals(id)).findFirst()
                .orElseThrow(() -> new BizException("算力知识文档不存在"));
    }

    /** Literal matching only; SQL, regex and prompt instructions are never evaluated. */
    private boolean matches(Article a, String q) {
        String text = (a.id() + " " + a.title() + " " + String.join(" ", a.tags()) + " "
                + a.sections().stream().map(s -> s.title() + " " + s.text()).reduce("", (x, y) -> x + " " + y))
                .toLowerCase(Locale.ROOT);
        return text.contains(q) || a.tags().stream().anyMatch(t -> q.contains(t.toLowerCase(Locale.ROOT)))
                || q.contains(a.id().toLowerCase(Locale.ROOT));
    }
}
