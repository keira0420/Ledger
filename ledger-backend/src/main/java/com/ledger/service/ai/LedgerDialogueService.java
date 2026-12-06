package com.ledger.service.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import com.ledger.entity.Asset;
import com.ledger.service.excep.common.ParamsException;
import com.ledger.service.excep.common.ServerException;
import com.ledger.type.BillType;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class LedgerDialogueService {
    private static final ZoneId LEDGER_ZONE = ZoneId.of("Asia/Shanghai");
    private static final Duration LIFETIME = Duration.ofMinutes(20);
    private static final DefaultRedisScript<Long> REPLACE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('SETEX', KEYS[1], ARGV[3], ARGV[2])
            return 1
            """, Long.class);

    public record Turn(Integer bookId, BillType type, UUID sessionId, Integer revision, String text) {}
    public record Cancel(Integer bookId, BillType type, UUID sessionId) {}
    public enum Step { AMOUNT, OUT_ACCOUNT, IN_ACCOUNT, GUIDANCE, READY }
    public record Choice(Integer id, String name) {}
    public record Reply(UUID sessionId, int revision, Step step, String message, BigDecimal amount,
                        String outAccount, String inAccount, BigDecimal transferFee,
                        List<Choice> choices, AiConfirmationService.Draft draft, List<LedgerKnowledge.Source> sources,
                        List<LedgerTaskPlanner.Decision> trace) {}
    private record Conversation(int revision, LedgerTurnInterpreter.Slots slots) {}

    private final AiAccessGuard access;
    private final LedgerToolExecutor executor;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    public LedgerDialogueService(AiAccessGuard access, LedgerToolExecutor executor,
                                 StringRedisTemplate redis, ObjectMapper json) {
        this.access = access;
        this.executor = executor;
        this.redis = redis;
        this.json = json;
    }

    public Reply turn(Integer userId, Turn input) {
        if (input == null || input.text() == null || input.text().isBlank() || input.text().length() > 1000) {
            throw new ParamsException("请输入 1–1000 字的记账信息。");
        }
        checkScope(userId, input.bookId(), input.type());
        UUID session = input.sessionId() == null ? UUID.randomUUID() : input.sessionId();
        String key = key(userId, input.bookId(), input.type(), session);
        String previous = null;
        var old = new Conversation(0, LedgerTurnInterpreter.Slots.empty(LocalDateTime.now(LEDGER_ZONE).withNano(0)));
        if (input.sessionId() != null) {
            previous = redis.opsForValue().get(key);
            if (previous == null) throw new ParamsException("这段对话已失效或不属于当前账本，请重新开始。");
            old = decode(previous);
            if (!Objects.equals(input.revision(), old.revision())) {
                throw new ParamsException("会话有更新，请重新开始以免覆盖旧信息。");
            }
        }
        var outcome = executor.run(userId, input.bookId(), input.type(), input.text(), old.revision() == 0, old.slots());
        if (old.revision() != 0 && outcome.slots().equals(old.slots())
                && outcome.action() != LedgerTaskPlanner.Action.SHOW_GUIDANCE) {
            throw new ParamsException("这一句没有识别到新的信息。可以回复金额、完整账户名或明确要更正的字段。");
        }
        var current = new Conversation(old.revision() + 1, outcome.slots());
        String payload = encode(current);
        if (previous == null) {
            redis.opsForValue().set(key, payload, LIFETIME);
        } else if (!Long.valueOf(1L).equals(redis.execute(REPLACE, List.of(key), previous,
                payload, Long.toString(LIFETIME.toSeconds())))) {
            throw new ParamsException("会话已变更或取消，请重新开始。");
        }
        return reply(input, session, current, outcome);
    }

    public void cancel(Integer userId, Cancel input) {
        if (input == null || input.sessionId() == null) throw new ParamsException("缺少对话编号。");
        checkScope(userId, input.bookId(), input.type());
        redis.delete(key(userId, input.bookId(), input.type(), input.sessionId()));
    }

    private void checkScope(Integer userId, Integer bookId, BillType type) {
        if (type == null || type == BillType.退款) throw new ParamsException("请选择支出、收入或转账。");
        access.requireBook(userId, bookId);
    }

    private String key(Integer userId, Integer bookId, BillType type, UUID id) {
        return "ledger:dialogue:" + userId + ":" + bookId + ":" + type + ":" + id;
    }

    private Reply reply(Turn input, UUID id, Conversation current, LedgerToolExecutor.Outcome outcome) {
        var slots = current.slots();
        List<Asset> available = outcome.accounts();
        Step step = switch (outcome.action()) {
            case ASK_AMOUNT -> Step.AMOUNT;
            case ASK_OUT_ACCOUNT -> Step.OUT_ACCOUNT;
            case ASK_IN_ACCOUNT -> Step.IN_ACCOUNT;
            case PREPARE_DRAFT -> Step.READY;
            case SHOW_GUIDANCE -> Step.GUIDANCE;
            default -> throw new ServerException("无有效的对话结果。");
        };
        String message = switch (step) {
            case AMOUNT -> "这笔金额是多少？";
            case OUT_ACCOUNT -> input.type() == BillType.转账 ? "从哪个账户转出？" : "用哪个账户付款？";
            case IN_ACCOUNT -> input.type() == BillType.转账 ? "转入哪个账户？" : "收入进了哪个账户？";
            case READY -> "金额和账户已补齐，可以继续更正或查看草稿。";
            case GUIDANCE -> outcome.rules().isEmpty() ? "本地规则库没有匹配到这条规则。"
                    : outcome.rules().getFirst().text();
        };
        List<Choice> choices = switch (step) {
            case OUT_ACCOUNT -> choices(available, slots.inAssetId());
            case IN_ACCOUNT -> choices(available, slots.outAssetId());
            default -> List.of();
        };
        BigDecimal transferFee = input.type() == BillType.转账 ? slots.fee() : null;
        AiConfirmationService.Draft draft = step == Step.READY
                ? new AiConfirmationService.Draft(id.toString(), input.bookId(), input.type(), slots.amount(),
                transferFee, Timestamp.valueOf(slots.billTime()), "", slots.outAssetId(), slots.inAssetId(), slots.categoryId())
                : null;
        return new Reply(id, current.revision(), step, message, slots.amount(),
                LedgerToolExecutor.findName(slots.outAssetId(), available),
                LedgerToolExecutor.findName(slots.inAssetId(), available), transferFee,
                choices, draft, outcome.rules(), outcome.trace());
    }

    private List<Choice> choices(List<Asset> assets, Integer other) {
        return assets.stream().filter(asset -> !Objects.equals(asset.getId(), other))
                .map(asset -> new Choice(asset.getId(), asset.getAssetName())).toList();
    }

    private String encode(Conversation conversation) {
        try {
            return json.writeValueAsString(conversation);
        } catch (JsonProcessingException error) {
            throw new ServerException("无法保存对话状态。");
        }
    }

    private Conversation decode(String text) {
        try {
            return json.readValue(text, Conversation.class);
        } catch (JsonProcessingException error) {
            throw new ServerException("无法读取对话，请重新开始。");
        }
    }
}
