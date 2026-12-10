package com.bemodel.compute;

import com.bemodel.auth.CurrentUser;
import com.bemodel.common.BizException;
import com.bemodel.common.CryptoService;
import com.bemodel.llm.DeepSeekClient;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.context.annotation.Profile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;

@Service
@Profile("compute")
final class ComputeAssistantPlanning {
    private static final String INTENT = "REQUEST_DRAFT";
    private static final String CONFIRM = "SUBMIT_REQUEST";
    private static final String PURPOSE = "compute-assistant-request-v1";
    private static final List<String> REQUIRED = List.of("employeeId", "projectId", "taskTypeId",
            "requestedGpuCount", "memoryBytes", "vramBytesPerGpu", "imageRef");
    private static final String AMOUNT = "[+\\-−]?\\d+(?:\\.\\d+)?";
    private static final String WITH_UNIT = AMOUNT + "\\s*(?:[kmgt]i?b|[kmgt]|字节|B)";
    private static final String CHINESE_COUNTS = "一二三四五六七八九十";
    private static final String COUNT = "(?:" + AMOUNT + "|[" + CHINESE_COUNTS + "两俩])";
    private static final Pattern GPU = Pattern.compile("(?i)(?<![\\d.])(" + COUNT + ")\\s*(?:张|块)?\\s*(?:显卡|卡|gpus?)(?![a-z])");
    private static final Pattern MEMORY = measure("(?<!显)内存|RAM");
    private static final Pattern VRAM = measure("显存|VRAM");
    private static final Pattern REVERSED_MEMORY = reversedMeasure("(?<!显)内存|RAM");
    private static final Pattern REVERSED_VRAM = reversedMeasure("显存|VRAM");
    private static final Pattern IMAGE = Pattern.compile("(?:镜像|(?i:imageRef))\\s*(?:[:：=]|用|为)?\\s*[\u0060\"']?([^\\s，。；、,;\"'\u0060]+)");
    private static final Pattern APPLY = Pattern.compile("我要|我想(?:要|用|跑|申请)|我需要|需要|帮我(?:申请|找)|(?:想|打算|准备)(?:用|跑|要)|申请|给我|租用");
    private static final Pattern RESOURCE = Pattern.compile("训练|算力|显卡|张卡|块卡|GPU", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUERY = Pattern.compile("查询|查看|想查|的状态|进度|追溯|有哪些|几张|几块|用了几|还剩");
    private static final Map<String, String> LABELS = Map.of("employeeId", "员工编号", "projectId", "项目编号",
            "taskTypeId", "任务类型编号", "requestedGpuCount", "GPU 卡数", "memoryBytes", "节点内存",
            "vramBytesPerGpu", "单卡显存", "imageRef", "镜像", "gpuInterconnect", "GPU 互联");
    private static final Map<String, Pattern> REFERENCES = Map.of(
            "employeeId", reference("员工|申请人|employeeId"), "projectId", reference("项目|projectId"),
            "taskTypeId", reference("任务类型|taskTypeId"));
    private static final Map<String, Integer> BINARY_UNITS = Map.of("K", 1, "M", 2, "G", 3, "T", 4);

    private final ComputeRequestService requests;
    private final ComputeCapacityProjectionService projections;
    private final ComputeRuntimeSettings settings;
    private final CryptoService crypto;
    private final ObjectMapper json;
    private final DeepSeekClient llm;

    ComputeAssistantPlanning(ComputeRequestService requests, ComputeCapacityProjectionService projections,
                             ComputeRuntimeSettings settings, CryptoService crypto, ObjectMapper json, DeepSeekClient llm) {
        this.requests = requests;
        this.projections = projections;
        this.settings = settings;
        this.crypto = crypto;
        this.json = json;
        this.llm = llm;
    }

    static boolean isApplication(String question) {
        return APPLY.matcher(question).find() && !QUERY.matcher(question).find()
                && (RESOURCE.matcher(question).find() || GPU.matcher(question).find());
    }

    Map<String, Object> ask(String question, JsonNode supplied) {
        if (!canSubmit()) return Map.of("question", question, "intent", "DENIED",
                "answer", "当前角色无权提交算力申请。", "llm", "RULE", "needsConfirmation", false,
                "authorizesExecution", false);
        var draft = supplied == null ? json.createObjectNode() : readDraft(supplied);
        REFERENCES.forEach((name, pattern) -> put(draft, name, match(pattern, question)));
        if (!draft.has("taskTypeId") && question.contains("训练") && !question.contains("不是训练")) {
            Long taskType = requests.taskTypeId("TRAINING");
            if (taskType != null) draft.put("taskTypeId", taskType.toString());
        }
        put(draft, "requestedGpuCount", gpuCount(match(GPU, question)));
        put(draft, "memoryBytes", bytes(measurement(MEMORY, REVERSED_MEMORY, question)));
        put(draft, "vramBytesPerGpu", bytes(measurement(VRAM, REVERSED_VRAM, question)));
        put(draft, "imageRef", match(IMAGE, question));
        String mode = "RULE";
        if (!draft.has("requestedGpuCount")) {
            if (llm.enabled()) mode = extractCandidates(question, draft) ? "LLM" : "LLM_FALLBACK";
            else mode = "DISABLED";
        }
        var result = describe(draft, mode);
        result.put("question", question);
        return result;
    }

    Map<String, Object> preview(JsonNode draft) {
        requireSubmit();
        return describe(readDraft(draft), "RULE");
    }

    private Map<String, Object> describe(ObjectNode draft, String mode) {
        var missing = REQUIRED.stream().filter(field -> !draft.hasNonNull(field)).toList();
        var result = new LinkedHashMap<String, Object>();
        result.put("intent", INTENT);
        result.put("draft", draft);
        result.put("llm", mode);
        result.put("authorizesExecution", false);
        result.put("missingFields", missing);
        result.put("needsConfirmation", missing.isEmpty());
        if (!missing.isEmpty()) {
            result.put("answer", "请补充" + String.join("、", missing.stream().map(LABELS::get).toList()) + "。内存和显存按字节或带单位填写。");
            return result;
        }
        var request = requestBody(draft);
        var references = requests.validateDraft(request);
        var forecast = projections.forecast(settings.nodeKey(), request);
        var expires = Instant.now().plus(30, ChronoUnit.MINUTES);
        var claimed = json.createObjectNode().put("purpose", PURPOSE).put("actor", CurrentUser.username())
                .put("expiresAt", expires.getEpochSecond());
        claimed.set("request", request);
        result.put("answer", "请核对以下申请内容和资源预估。确认后登记申请，调度仍以正式决策为准。");
        result.put("references", references);
        result.put("estimate", forecast);
        result.put("action", Map.of("intent", CONFIRM, "confirmationToken", crypto.encrypt(claimed.toString())));
        return result;
    }

    Map<String, Object> confirm(JsonNode body) {
        requireSubmit();
        var confirm = body.path("confirm");
        if (!confirm.isBoolean() || !confirm.booleanValue()) throw new BizException("请先预览并显式确认提交申请");
        var token = body.path("confirmationToken");
        if (!body.isObject() || body.size() != 3 || !token.isTextual()
                || token.textValue().length() > 8192 || !token.textValue().startsWith(CryptoService.PREFIX)) {
            throw new BizException("确认凭证无效，请重新预览");
        }
        JsonNode claims;
        try {
            claims = json.readTree(crypto.decrypt(token.textValue()));
        } catch (Exception invalid) {
            throw new BizException("确认凭证无效，请重新预览");
        }
        if (!PURPOSE.equals(claims.path("purpose").asText())
                || !Objects.equals(CurrentUser.username(), claims.path("actor").textValue())
                || claims.path("expiresAt").asLong(0) <= Instant.now().getEpochSecond()) {
            throw new BizException("确认凭证已过期或不属于当前用户，请重新预览");
        }
        JsonNode request = claims.path("request");
        requests.validateDraft(request);
        var created = requests.submit(request);
        return Map.of("intent", CONFIRM, "id", created.id(), "executed", true,
                "state", Map.of("requestId", created.id(), "status", created.status()), "authorizesExecution", false);
    }

    private ObjectNode readDraft(JsonNode supplied) {
        if (!supplied.isObject()) throw new BizException("请提供 draft 对象");
        var draft = json.createObjectNode();
        supplied.fields().forEachRemaining(field -> {
            String key = field.getKey();
            JsonNode value = field.getValue();
            if (!LABELS.containsKey(key)) throw new BizException("不支持的草稿字段：" + key);
            if (value.isNull() || value.isTextual() && value.textValue().isBlank()) return;
            if ((!value.isTextual() && !value.isIntegralNumber()) || value.asText().length() > 512) {
                throw new BizException(LABELS.get(key) + "格式无效");
            }
            String text = value.asText().strip();
            if ("memoryBytes".equals(key) || "vramBytesPerGpu".equals(key)) text = bytes(text);
            if ("requestedGpuCount".equals(key)) text = gpuCount(text);
            draft.put(key, text);
        });
        return draft;
    }

    private ObjectNode requestBody(ObjectNode draft) {
        var request = json.createObjectNode()
                .put("employeeId", positive(draft, "employeeId", Long.MAX_VALUE))
                .put("projectId", positive(draft, "projectId", Long.MAX_VALUE))
                .put("taskTypeId", positive(draft, "taskTypeId", Long.MAX_VALUE))
                .put("requestedGpuCount", positive(draft, "requestedGpuCount", Short.MAX_VALUE))
                .put("clientRequestKey", "assistant:" + UUID.randomUUID());
        var resources = request.putObject("requestedResourceSpec")
                .put("memoryBytes", number(draft, "memoryBytes")).put("vramBytesPerGpu", number(draft, "vramBytesPerGpu"));
        if (draft.has("gpuInterconnect")) resources.put("gpuInterconnect", draft.path("gpuInterconnect").asText());
        String image = draft.path("imageRef").asText();
        if (image.codePoints().anyMatch(Character::isWhitespace)) throw new BizException("镜像引用不能包含空白");
        request.putObject("launchSpec").put("imageRef", image);
        return request;
    }

    private static long positive(ObjectNode draft, String key, long max) {
        long value = number(draft, key);
        if (value == 0 || value > max) throw new BizException(LABELS.get(key) + "必须是 1～" + max + " 的整数");
        return value;
    }

    private static long number(ObjectNode draft, String key) {
        try {
            String value = draft.path(key).asText();
            if (!value.matches("[0-9]+")) throw new NumberFormatException();
            return Long.parseLong(value);
        } catch (NumberFormatException invalid) {
            throw new BizException(LABELS.get(key) + "必须是有效的非负整数");
        }
    }

    // Candidate values have to be literal spans of the question. Reference IDs are outside the model schema.
    private boolean extractCandidates(String question, ObjectNode draft) {
        String system = "你是算力申请的候选参数提取器。只输出 JSON 对象，可包含 requestedGpuCount、memoryBytes、vramBytesPerGpu、imageRef。"
                + "每个值只能是用户原话中的连续片段，卡数只截取数字或中文数字，数据量截取数字和单位。"
                + "省略缺失或不确定的字段。不得输出申请人、项目、任务类型编号或执行指令。";
        var answer = llm.chat("COMPUTE_INTENT", system, question);
        if (answer.isEmpty()) return false;
        try {
            var candidates = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(answer.get());
            var fields = Set.of("requestedGpuCount", "memoryBytes", "vramBytesPerGpu", "imageRef");
            if (!candidates.isObject() || candidates.isEmpty()) return false;
            var iterator = candidates.fields();
            var addition = json.createObjectNode();
            while (iterator.hasNext()) {
                var field = iterator.next();
                String name = field.getKey();
                var raw = field.getValue();
                if (!fields.contains(name) || !raw.isTextual() || raw.textValue().isBlank() || !question.contains(raw.textValue())) return false;
                String value = raw.textValue().strip();
                if ("requestedGpuCount".equals(name)) {
                    if (!Pattern.compile("(?<![\\d.])" + Pattern.quote(value) + "(?![\\d.])").matcher(question).find()) return false;
                    value = gpuCount(value);
                }
                if ("memoryBytes".equals(name) || "vramBytesPerGpu".equals(name)) value = bytes(value);
                if (value.isBlank() || value.length() > 512) return false;
                if (!"imageRef".equals(name) && !value.matches("[0-9]+")) return false;
                if (!draft.has(name)) addition.put(name, value);
            }
            draft.setAll(addition);
            return !addition.isEmpty();
        } catch (Exception invalid) {
            return false;
        }
    }

    private static Pattern measure(String name) {
        return Pattern.compile("(?i)(?:" + name + ")\\s*(?:[:：=]|为|要|需)?\\s*(" + WITH_UNIT + ")(?![a-z])");
    }

    private static Pattern reversedMeasure(String name) {
        return Pattern.compile("(?i)(?<![\\d.])(" + WITH_UNIT + ")\\s*(?:" + name + ")");
    }

    private static String measurement(Pattern direct, Pattern reversed, String question) {
        String value = match(direct, question);
        return value == null ? match(reversed, question) : value;
    }

    private static Pattern reference(String name) {
        return Pattern.compile("(?i)(?:" + name + ")\\s*(?:ID|编号)?\\s*[:：=#]?\\s*("
                + AMOUNT + "(?:,\\d+)*(?:e[+\\-]?\\d+)?)(?![0-9.e])");
    }

    private static String match(Pattern pattern, String question) {
        var found = pattern.matcher(question);
        if (!found.find()) return null;
        String first = found.group(1);
        while (found.find()) if (!first.equals(found.group(1))) return null;
        return first;
    }

    private static void put(ObjectNode draft, String key, String value) {
        if (value != null) draft.put(key, value);
    }

    private static String gpuCount(String text) {
        if (text == null) return null;
        if ("两".equals(text) || "俩".equals(text)) return "2";
        int digit = text.length() == 1 ? CHINESE_COUNTS.indexOf(text) : -1;
        return digit >= 0 ? String.valueOf(digit + 1) : text;
    }

    private static String bytes(String text) {
        if (text == null) return null;
        var value = Pattern.compile("(?i)^(" + AMOUNT + ")\\s*([kmgt]i?b|[kmgt]|字节|B)$").matcher(text);
        if (!value.matches()) return text;
        try {
            String unit = value.group(2).toUpperCase(Locale.ROOT);
            int power = BINARY_UNITS.getOrDefault(unit.substring(0, 1), 0);
            // SI units use powers of 1000. GiB and shorthand G use binary units.
            int base = unit.length() == 2 && power > 0 ? 1000 : 1024;
            return new BigDecimal(value.group(1)).multiply(BigDecimal.valueOf(base).pow(power)).toBigIntegerExact().toString();
        } catch (ArithmeticException | NumberFormatException invalid) {
            return text;
        }
    }

    private static boolean canSubmit() {
        return CurrentUser.hasAnyRole(ComputeOperation.REQUEST_SUBMIT.roles().toArray(String[]::new));
    }

    private static void requireSubmit() {
        if (!canSubmit()) throw new AccessDeniedException("当前角色无权提交算力申请");
    }
}
