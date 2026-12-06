package com.ledger.service.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import com.ledger.mapper.AssetMapper;
import com.ledger.mapper.BillCategoryMapper;
import com.ledger.mapper.LedgerLockMapper;
import com.ledger.service.BillService;
import com.ledger.service.excep.common.ParamsException;
import com.ledger.type.BillType;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;

@Service
@RequiredArgsConstructor
public class LedgerBatchDialogue {
    private static final Duration LIFETIME = Duration.ofMinutes(20);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final BigDecimal MAX_MONEY = new BigDecimal("99999999.99");

    public enum Kind {
        EXPENSE, REPAYMENT, REIMBURSEMENT, SHARE_PAYMENT, TRANSFER, REFUND, CLAIM, RECEIVABLE, PAYABLE, REJECTION;

        public boolean pending() { return this == CLAIM || this == RECEIVABLE || this == PAYABLE; }
        BillType billType() {
            return switch (this) {
                case EXPENSE, SHARE_PAYMENT -> BillType.支出;
                case REPAYMENT, REIMBURSEMENT -> BillType.收入;
                case TRANSFER -> BillType.转账;
                case REFUND -> BillType.退款;
                default -> null;
            };
        }
        Kind settlementKind() {
            return switch (this) {
                case REPAYMENT -> RECEIVABLE;
                case REIMBURSEMENT, REJECTION -> CLAIM;
                case SHARE_PAYMENT -> PAYABLE;
                default -> null;
            };
        }
    }

    public record Turn(Integer bookId, UUID sessionId, Integer revision, String text, String itemId, String targetId) {}
    public record Confirm(Integer bookId, UUID sessionId, Integer revision) {}
    public record Entry(String id, Kind kind, String label, String person, LocalDate date, BigDecimal amount,
                        BigDecimal invoiceAmount, String outAccount, String inAccount, BigDecimal fee,
                        String origin, String reference, Boolean submitted, String selected) {}
    public record Target(String id, String label, String person, LocalDate date, BigDecimal remaining,
                         Integer originPayId) {}
    public record Item(Entry entry, List<String> missing, List<Target> candidates, Target target) {}
    public record Totals(BigDecimal out, BigDecimal in, BigDecimal net, BigDecimal pendingIn, BigDecimal pendingOut) {}
    public record Reply(UUID sessionId, int revision, List<Item> items, boolean ready, String message, Totals totals,
                        List<Target> pending, List<LedgerKnowledge.Source> sources, List<String> tools,
                        LedgerBatchRouting.Source interpretation) {}
    public record SavedEntry(String id, Kind kind, Integer billId, Integer originPayId, String settlementId) {}
    public record Saved(List<SavedEntry> entries, int newBills, boolean alreadySaved) {}
    private record State(int revision, List<Entry> entries, Map<String, String> targets, boolean ready) {}
    private record Preview(List<Item> items, List<String> tools) {}

    private final AiAccessGuard access;
    private final LedgerLockMapper locks;
    private final AssetMapper assets;
    private final BillCategoryMapper categories;
    private final LedgerKnowledge knowledge;
    private final LedgerBatchRouting routing;
    private final LedgerBatchStore store;
    private final BillService bills;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final PlatformTransactionManager transactions;

    public Reply turn(int user, Turn input) {
        access.requireBook(user, input.bookId());
        UUID session = input.sessionId() == null ? UUID.randomUUID() : input.sessionId();
        State old = input.sessionId() == null ? new State(0, List.of(), Map.of(), false)
                : loadActive(user, input.bookId(), session, input.revision());
        LocalDate today = LocalDate.now(ZONE);
        var decision = new LedgerBatchRouting.Decision(LedgerBatchInterpreter.Plan.empty(), LedgerBatchRouting.Source.LOCAL);
        if (input.targetId() == null) {
            if (input.text() == null || input.text().isBlank() || input.text().length() > 1000)
                throw new ParamsException("请输入 1–1000 字的记账信息。");
            decision = routing.interpret(user, input.text().strip(), old.entries(), today, accounts(user).keySet());
        }
        var result = decision;
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction.execute(status -> finishTurn(user, input, session, old, today, result));
    }

    private Reply finishTurn(int user, Turn input, UUID session, State old, LocalDate today,
                             LedgerBatchRouting.Decision decision) {
        requireBook(user, input.bookId());
        if (input.sessionId() != null) loadActive(user, input.bookId(), session, input.revision());
        String key = key(user, input.bookId(), session);
        var rows = new ArrayList<>(old.entries());
        var plan = decision.plan();
        if (input.targetId() != null) {
            int index = indexById(rows, input.itemId());
            Entry row = rows.get(index);
            rows.set(index, update(row, null, row.kind(), row.label(), input.targetId(), today));
        } else {
            apply(rows, plan.changes(), today);
        }

        var sources = plan.ruleQuestion() == null ? List.<LedgerKnowledge.Source>of() : knowledge.search(plan.ruleQuestion());
        Map<String, Integer> accounts = accounts(user);
        var preview = preview(user, input.bookId(), rows, accounts);
        var tools = new ArrayList<>(preview.tools());
        if (plan.ruleQuestion() != null) tools.add("RETRIEVE_RULES");
        var pending = List.<Target>of();
        if (plan.summary() != null) {
            tools.add("LOOKUP_PENDING");
            String query = plan.summary();
            try { pending = store.pending(user, input.bookId()).stream().map(LedgerBatchDialogue::target)
                    .filter(target -> matches(target, query)).toList(); }
            catch (QueryTimeoutException e) { tools.add("LOOKUP_TIMEOUT"); }
        }
        boolean ready = plan.clarification() == null && !rows.isEmpty()
                && preview.items().stream().allMatch(item -> item.missing().isEmpty());
        var targets = new HashMap<String, String>();
        for (Item item : preview.items()) {
            if (item.target() != null) targets.put(item.entry().id(), item.target().id());
            if (input.targetId() != null && item.entry().id().equals(input.itemId())
                    && (item.target() == null || !input.targetId().equals(item.target().id())))
                throw new ParamsException("这条原事项当前不可用，请重新核对。");
        }
        int revision = old.revision() + 1;
        redis.opsForValue().set(key, encode(new State(revision, rows, targets, ready)), LIFETIME);
        String message = message(preview.items(), ready, plan, sources, pending, tools);
        return new Reply(session, revision, preview.items(), ready, message, totals(rows), pending, sources,
                tools.stream().distinct().toList(), decision.source());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED, rollbackFor = Exception.class)
    public Saved confirm(int user, Confirm input) {
        requireBook(user, input.bookId());
        if (input.sessionId() == null || input.revision() == null) throw new ParamsException("缺少确认编号或版本。");
        String session = input.sessionId().toString();
        var prior = store.saved(user, input.bookId(), session);
        if (prior != null) {
            if (prior.revision() != input.revision()) throw new ParamsException("该版本已经变更。");
            Saved saved = decode(prior.json(), Saved.class);
            return new Saved(saved.entries(), saved.newBills(), true);
        }
        State state = loadActive(user, input.bookId(), input.sessionId(), input.revision());
        if (!state.ready()) throw new ParamsException("请先补齐草稿。");
        Map<String, Integer> accounts = accounts(user);
        var pinned = state.entries().stream().map(row -> update(row, null, row.kind(), row.label(),
                state.targets().get(row.id()), row.date())).toList();
        List<Item> validated = preview(user, input.bookId(), pinned, accounts).items();
        if (validated.stream().anyMatch(item -> !item.missing().isEmpty()))
            throw new ParamsException("账户或原事项已变化，请返回草稿重新核对。");

        var written = new ArrayList<SavedEntry>();
        var origins = new HashMap<String, Integer>();
        for (Item item : validated.stream().sorted(Comparator.comparingInt(candidate -> order(candidate.entry().kind()))).toList()) {
            Entry row = item.entry();
            Target target = item.target();
            Integer origin = target == null ? null : target.originPayId();
            String settlement = target != null && row.kind().settlementKind() != null ? target.id() : null;
            if (filled(row.origin())) {
                origin = origins.get(row.origin());
                if (origin == null) throw new ParamsException("请核对关联支出。");
            }
            Integer billId = null;
            if (row.kind().pending()) {
                store.insertPending(user, input.bookId(), row, origin);
                settlement = row.id();
            } else {
                if (settlement != null) store.settle(user, input.bookId(), settlement, row.amount(), row.kind() == Kind.REJECTION);
                if (row.kind().billType() != null) {
                    billId = writeBill(input.bookId(), row, accounts, origin);
                    if (row.kind() == Kind.EXPENSE) origins.put(row.label(), billId);
                }
            }
            store.addEntry(user, input.bookId(), session, row, billId, origin, settlement);
            written.add(new SavedEntry(row.id(), row.kind(), billId, origin, settlement));
        }
        var saved = new Saved(written, (int) written.stream().filter(entry -> entry.billId() != null).count(), false);
        store.save(user, input.bookId(), session, state.revision(), encode(saved));
        return saved;
    }

    private Preview preview(int user, int book, List<Entry> rows, Map<String, Integer> accounts) {
        var tools = new ArrayList<String>();
        if (rows.isEmpty()) return new Preview(List.of(), tools);
        tools.add("LOOKUP_ACCOUNTS");
        List<LedgerBatchStore.Pending> pending = List.of();
        List<LedgerBatchStore.Expense> expenses = List.of();
        boolean lookupFailed = false;
        try {
            if (rows.stream().anyMatch(LedgerBatchDialogue::needsPending)) {
                tools.add("LOOKUP_PENDING");
                pending = store.pending(user, book);
            }
            if (rows.stream().anyMatch(row -> row.kind() == Kind.REFUND)) {
                tools.add("LOOKUP_EXPENSE");
                expenses = store.refundable(book);
            }
        } catch (QueryTimeoutException e) {
            tools.add("LOOKUP_TIMEOUT");
            lookupFailed = true;
        }
        var items = new ArrayList<Item>();
        for (Entry row : rows) {
            var missing = new ArrayList<String>();
            if (!money(row.amount(), false)) missing.add("准确金额");
            BillType type = row.kind().billType();
            if ((type == BillType.支出 || type == BillType.转账) && !accounts.containsKey(row.outAccount())) missing.add("付款账户");
            if ((type == BillType.收入 || type == BillType.转账 || type == BillType.退款) && !accounts.containsKey(row.inAccount())) missing.add("收款账户");
            if (type == BillType.转账 && (Objects.equals(row.inAccount(), row.outAccount()) && filled(row.inAccount())))
                missing.add("不同的转入和转出账户");
            if (type == BillType.转账 && row.fee() != null
                    && (!money(row.fee(), true) || (row.amount() != null && row.fee().compareTo(row.amount()) > 0)))
                missing.add("有效手续费");
            if (row.invoiceAmount() != null && !money(row.invoiceAmount(), false)) missing.add("有效发票金额");
            if (filled(row.origin()) && rows.stream().filter(origin -> origin.kind() == Kind.EXPENSE && row.origin().equals(origin.label())).count() != 1)
                missing.add("明确的关联支出");
            List<Target> candidates = List.of();
            Target chosen = null;
            if (needsPending(row) || row.kind() == Kind.REFUND) {
                if (row.kind() == Kind.REFUND) {
                    candidates = expenses.stream().map(expense -> new Target("bill:" + expense.id(), expense.label(), null,
                            expense.date(), expense.remaining(), expense.id())).filter(candidate -> matches(candidate, row.reference())).toList();
                } else {
                    candidates = pending.stream().filter(record -> record.kind() == row.kind().settlementKind())
                            .map(LedgerBatchDialogue::target).filter(candidate -> matches(candidate, row.reference())).toList();
                }
                if (filled(row.selected())) {
                    chosen = candidates.stream().filter(candidate -> row.selected().equals(candidate.id())).findFirst().orElse(null);
                } else if (candidates.size() == 1) {
                    chosen = candidates.getFirst();
                }
                if (lookupFailed) missing.add("原事项查询暂不可用");
                else if (chosen == null) missing.add(candidates.isEmpty() ? "可关联的原事项" : "具体是哪笔原事项");
                else if (row.amount() != null && row.amount().compareTo(chosen.remaining()) > 0) missing.add("未超过原事项剩余金额的数值");
            }
            items.add(new Item(row, missing, candidates, chosen));
        }
        return new Preview(items, tools);
    }

    private Integer writeBill(int book, Entry row, Map<String, Integer> accounts, Integer origin) {
        BillType type = row.kind().billType();
        Integer category = null;
        if (type == BillType.支出 || type == BillType.收入) {
            var defaults = categories.selectBillCategoryByBookType(book, type);
            if (defaults.isEmpty()) throw new ParamsException("请先为当前账本添加收支分类。");
            String preferred = type == BillType.支出 && row.label().matches(".*(午|早|晚)(饭|餐).*") ? "三餐" : "其它";
            category = defaults.stream().filter(item -> preferred.equals(item.getBillCategoryName()))
                    .findFirst().orElse(defaults.getFirst()).getId();
        }
        return bills.addBill(book, accounts.get(row.inAccount()), accounts.get(row.outAccount()),
                type == BillType.退款 ? origin : null, category, type, row.amount(), row.fee(),
                Timestamp.valueOf(row.date().atTime(12, 0)), row.label() + (filled(row.person()) ? " · " + row.person() : ""), false, null);
    }

    private static boolean needsPending(Entry row) {
        return row.kind().settlementKind() != null && (row.kind() != Kind.REPAYMENT || !filled(row.origin()));
    }

    private static int order(Kind kind) {
        if (kind == Kind.EXPENSE) return 0;
        return kind.pending() ? 1 : 2;
    }

    private static Target target(LedgerBatchStore.Pending row) {
        return new Target(row.id(), row.label(), row.person(), row.date(), row.remaining(), row.originPayId());
    }

    private static boolean matches(Target target, String query) {
        if (!filled(query)) return true;
        LocalDate date = target.date();
        String candidate = target.label() + " " + Objects.toString(target.person(), "") + " " + date
                + " " + date.getMonthValue() + "月" + date.getDayOfMonth() + "日";
        String searchable = normalizeReference(candidate);
        return Arrays.stream(normalizeReference(query.strip()).replaceAll("(?<![0-9\\s])(?=[0-9]{1,2}月)", " ")
                .split("\\s+")).filter(term -> !Set.of("出差", "差旅", "上次", "那顿", "那笔").contains(term))
                .allMatch(searchable::contains);
    }

    private static String normalizeReference(String text) {
        return text.replace("午餐", "午饭").replace("晚餐", "晚饭").replace("早餐", "早饭")
                .replace("住宿", "酒店");
    }

    private static String message(List<Item> items, boolean ready, LedgerBatchInterpreter.Plan plan,
                                  List<LedgerKnowledge.Source> sources, List<Target> pending, List<String> tools) {
        if (plan.ruleQuestion() != null) return sources.isEmpty() ? "规则库里没有这条政策，请提供相关规定。" : sources.getFirst().text();
        if (tools.contains("LOOKUP_TIMEOUT")) return "暂时查不到原事项，已保留本轮信息。可以发「重新查一下」。";
        if (plan.summary() != null) return pending.isEmpty() ? "当前账本没有匹配的待结算事项。"
                : "找到 " + pending.size() + " 条待结算事项，剩余金额见下方。";
        if (plan.clarification() != null) return plan.clarification();
        if (ready) return "已准备好 " + items.size() + " 个事项，请核对后确认。";
        return items.stream().filter(item -> !item.missing().isEmpty()).findFirst()
                .map(item -> "请补充「" + item.entry().label() + "」的" + String.join("、", item.missing()) + "。")
                .orElse("请描述每笔事项、实际金额和付款或收款账户。");
    }

    private static Totals totals(List<Entry> rows) {
        BigDecimal out = BigDecimal.ZERO, in = BigDecimal.ZERO, pendingIn = BigDecimal.ZERO, pendingOut = BigDecimal.ZERO;
        for (Entry row : rows) {
            if (!money(row.amount(), false)) continue;
            switch (row.kind()) {
                case EXPENSE, SHARE_PAYMENT -> out = out.add(row.amount());
                case REPAYMENT, REIMBURSEMENT, REFUND -> in = in.add(row.amount());
                case TRANSFER -> out = out.add(Objects.requireNonNullElse(row.fee(), BigDecimal.ZERO));
                case CLAIM, RECEIVABLE -> pendingIn = pendingIn.add(row.amount());
                case PAYABLE -> pendingOut = pendingOut.add(row.amount());
                default -> { }
            }
        }
        return new Totals(out, in, out.subtract(in), pendingIn, pendingOut);
    }

    private static void apply(List<Entry> rows, List<LedgerBatchInterpreter.Change> changes, LocalDate today) {
        int previousCount = rows.size();
        var removed = new TreeSet<Integer>(Comparator.reverseOrder());
        for (var change : changes) {
            if (change.row() != null) {
                int index = change.row() - 1;
                if (index < 0 || index >= previousCount) throw new ParamsException("请说明要修改哪一项。");
                if (change.remove()) removed.add(index);
                else {
                    Entry row = rows.get(index);
                    rows.set(index, update(row, change, row.kind(), row.label(),
                            change.reference() == null ? row.selected() : null, today));
                }
            } else if (change.kind() != null && filled(change.label()) && !change.remove()) {
                rows.add(update(null, change, change.kind(), change.label().strip(), null, today));
            }
        }
        removed.forEach(index -> rows.remove(index.intValue()));
        if (rows.size() > 12) throw new ParamsException("每次最多处理 12 个事项。");
    }

    private static Entry update(Entry old, LedgerBatchInterpreter.Change change, Kind kind, String label,
                                String selected, LocalDate today) {
        Entry base = old == null ? new Entry(UUID.randomUUID().toString(), kind, label, null, today, null, null,
                null, null, null, null, null, null, null) : old;
        if (change == null) return new Entry(base.id(), base.kind(), base.label(), base.person(), base.date(), base.amount(),
                base.invoiceAmount(), base.outAccount(), base.inAccount(), base.fee(), base.origin(), base.reference(), base.submitted(), selected);
        return new Entry(base.id(), kind, label, prefer(change.person(), base.person()), prefer(change.date(), base.date()),
                prefer(change.amount(), base.amount()), prefer(change.invoiceAmount(), base.invoiceAmount()),
                prefer(change.outAccount(), base.outAccount()), prefer(change.inAccount(), base.inAccount()),
                prefer(change.fee(), base.fee()), prefer(change.origin(), base.origin()), prefer(change.reference(), base.reference()),
                prefer(change.submitted(), base.submitted()), selected);
    }

    private static <T> T prefer(T value, T fallback) { return value == null ? fallback : value; }
    private static boolean filled(String value) { return value != null && !value.isBlank(); }
    private static boolean money(BigDecimal value, boolean zeroAllowed) {
        return value != null && value.scale() <= 2 && value.compareTo(MAX_MONEY) <= 0 && (zeroAllowed ? value.signum() >= 0 : value.signum() > 0);
    }
    private static int indexById(List<Entry> entries, String id) {
        for (int i = 0; i < entries.size(); i++) if (entries.get(i).id().equals(id)) return i;
        throw new ParamsException("没有找到要关联的草稿。");
    }
    private Map<String,Integer> accounts(int user) {
        var result = new HashMap<String,Integer>();
        for (var asset : assets.selectAssetByUserId(user)) result.merge(asset.getAssetName(), asset.getId(), (first, second) -> -1);
        result.values().removeIf(id -> id == -1);
        return result;
    }
    private void requireBook(int user, Integer book) {
        access.requireBook(user, book);
        if (locks.book(book) == null) throw new ParamsException("账本已不存在。");
    }
    private State loadActive(int user, int book, UUID session, Integer revision) {
        if (store.saved(user, book, session.toString()) != null) throw new ParamsException("这批账单已保存，请开启新对话。");
        String raw = redis.opsForValue().get(key(user, book, session));
        if (raw == null) throw new ParamsException("草稿已过期或不属于当前账本，请开启新对话。");
        State state = decode(raw, State.class);
        if (!Objects.equals(revision, state.revision())) throw new ParamsException("草稿版本已更新，请重新核对。");
        return state;
    }
    private String key(int user, int book, UUID session) { return "ledger:batch:" + user + ":" + book + ":" + session; }
    private String encode(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法保存多笔草稿。", e); }
    }
    private <T> T decode(String value, Class<T> type) {
        try { return json.readValue(value, type); }
        catch (JsonProcessingException e) { throw new IllegalStateException("无法读取多笔草稿。", e); }
    }
}
