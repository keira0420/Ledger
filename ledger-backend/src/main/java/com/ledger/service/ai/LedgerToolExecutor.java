package com.ledger.service.ai;

import org.springframework.stereotype.Component;
import com.ledger.entity.Asset;
import com.ledger.entity.BillCategory;
import com.ledger.mapper.AssetMapper;
import com.ledger.mapper.BillCategoryMapper;
import com.ledger.service.ai.LedgerTaskPlanner.Action;
import com.ledger.service.excep.common.ParamsException;
import com.ledger.service.excep.common.ServerException;
import com.ledger.type.BillType;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

@Component
class LedgerToolExecutor {
    private static final int MAX_STEPS = 6;
    private static final Pattern DOMAIN = Pattern.compile("手续费|规则|退款|转账|账户|账本|分类|草稿|入账|保存|金额精度");
    private static final Pattern QUESTION = Pattern.compile("怎么|如何|为什么|能不能|是多少|算多少|到账多少|什么意思|什么规则|规则是什么");
    private static final Pattern UPDATE = Pattern.compile("改成|改为|更正为|换成|改用");

    record Outcome(Action action, LedgerTurnInterpreter.Slots slots, List<Asset> accounts,
                   List<LedgerKnowledge.Source> rules, List<LedgerTaskPlanner.Decision> trace) {}

    private final AssetMapper assets;
    private final BillCategoryMapper categories;
    private final LedgerKnowledge knowledge;
    private final LedgerTaskPlanner planner;
    private final LedgerTurnInterpreter interpreter = new LedgerTurnInterpreter();

    LedgerToolExecutor(AssetMapper assets, BillCategoryMapper categories, LedgerKnowledge knowledge,
                       LedgerTaskPlanner planner) {
        this.assets = assets;
        this.categories = categories;
        this.knowledge = knowledge;
        this.planner = planner;
    }

    Outcome run(Integer userId, Integer bookId, BillType type, String text, boolean initial,
                LedgerTurnInterpreter.Slots old) {
        boolean guidance = DOMAIN.matcher(text).find() && QUESTION.matcher(text).find() && !UPDATE.matcher(text).find();
        var turn = new ToolState(old, type, guidance);
        var trace = new ArrayList<LedgerTaskPlanner.Decision>();
        for (int step = 0; step < MAX_STEPS; step++) {
            List<Action> allowed = turn.allowed();
            var decision = planner.choose(turn.observe(type, text, initial, trace), allowed);
            if (!allowed.contains(decision.action())) throw new ServerException("规划动作未通过校验。");
            trace.add(decision);
            switch (decision.action()) {
                case LOOKUP_ACCOUNTS -> turn.accounts = assets.selectAssetByUserId(userId);
                case LOOKUP_CATEGORIES -> turn.categories = categories.selectBillCategoryByBookType(bookId, type);
                case RETRIEVE_RULES -> turn.rules = knowledge.search(text);
                case COLLECT_FIELDS -> {
                    if (turn.accounts.isEmpty()) throw new ParamsException("请先添加至少一个账户。");
                    if (type == BillType.转账 && turn.accounts.size() < 2) {
                        throw new ParamsException("转账需要两个不同的账户。");
                    }
                    var scoped = retainAvailable(old, turn.accounts, turn.categories);
                    turn.slots = interpreter.apply(scoped, type, text, turn.accounts, turn.categories);
                    turn.collected = true;
                }
                case ASK_AMOUNT, ASK_OUT_ACCOUNT, ASK_IN_ACCOUNT, PREPARE_DRAFT, SHOW_GUIDANCE -> {
                    return new Outcome(decision.action(), turn.slots,
                            turn.accounts == null ? List.of() : turn.accounts,
                            turn.rules == null ? List.of() : turn.rules, List.copyOf(trace));
                }
            }
        }
        throw new ServerException("对话步骤超过限制，请重新开始。");
    }

    private LedgerTurnInterpreter.Slots retainAvailable(LedgerTurnInterpreter.Slots slots,
                                                        List<Asset> accounts, List<BillCategory> options) {
        Integer out = findName(slots.outAssetId(), accounts) == null ? null : slots.outAssetId();
        Integer in = findName(slots.inAssetId(), accounts) == null ? null : slots.inAssetId();
        Integer category = options.stream().anyMatch(item -> Objects.equals(item.getId(), slots.categoryId()))
                ? slots.categoryId() : null;
        return new LedgerTurnInterpreter.Slots(slots.amount(), slots.fee(), out, in, category, slots.billTime());
    }

    static String findName(Integer id, List<Asset> accounts) {
        return accounts.stream().filter(asset -> Objects.equals(id, asset.getId()))
                .map(Asset::getAssetName).findFirst().orElse(null);
    }

    private static final class ToolState {
        private final BillType type;
        private final boolean guidance;
        private List<Asset> accounts;
        private List<BillCategory> categories;
        private List<LedgerKnowledge.Source> rules;
        private LedgerTurnInterpreter.Slots slots;
        private boolean collected;

        private ToolState(LedgerTurnInterpreter.Slots slots, BillType type, boolean guidance) {
            this.slots = slots;
            this.type = type;
            this.guidance = guidance;
            if (type == BillType.转账) categories = List.of();
        }

        private List<Action> allowed() {
            if (guidance) {
                if (rules == null) return List.of(Action.RETRIEVE_RULES);
                if (accounts == null && (slots.outAssetId() != null || slots.inAssetId() != null)) {
                    return List.of(Action.LOOKUP_ACCOUNTS);
                }
                return List.of(Action.SHOW_GUIDANCE);
            }
            var actions = new ArrayList<Action>();
            if (collected) {
                if (slots.amount() == null) actions.add(Action.ASK_AMOUNT);
                if (type != BillType.收入 && slots.outAssetId() == null) actions.add(Action.ASK_OUT_ACCOUNT);
                if (type != BillType.支出 && slots.inAssetId() == null) actions.add(Action.ASK_IN_ACCOUNT);
                if (actions.isEmpty()) actions.add(Action.PREPARE_DRAFT);
            } else {
                if (accounts == null) actions.add(Action.LOOKUP_ACCOUNTS);
                if (categories == null) actions.add(Action.LOOKUP_CATEGORIES);
                if (actions.isEmpty()) actions.add(Action.COLLECT_FIELDS);
            }
            if (rules == null) actions.add(Action.RETRIEVE_RULES);
            return actions;
        }

        private LedgerTaskPlanner.Observation observe(BillType type, String text, boolean initial,
                                                       List<LedgerTaskPlanner.Decision> trace) {
            boolean budget = trace.stream().noneMatch(step -> "RULE_FALLBACK".equals(step.source()))
                    && trace.stream().filter(step -> "MODEL".equals(step.source())).count() < 2;
            return new LedgerTaskPlanner.Observation(type, text, initial, guidance, budget,
                    trace.stream().map(LedgerTaskPlanner.Decision::action).toList(),
                    accounts == null ? null : accounts.size(), categories == null ? null : categories.size(),
                    slots.amount() != null, slots.outAssetId() != null, slots.inAssetId() != null,
                    rules == null ? List.of() : rules);
        }
    }
}
