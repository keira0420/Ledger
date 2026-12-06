package com.ledger.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.Arguments;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import com.ledger.service.BillService;
import com.ledger.service.ai.LedgerBatchInterpreter.Change;
import com.ledger.service.ai.LedgerBatchInterpreter.Plan;
import com.ledger.type.BillType;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static com.ledger.service.ai.LedgerBatchDialogue.Kind.*;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@EnabledIfSystemProperty(named = "integration", matches = "true")
class LedgerBatchIntegrationTest {
    private static final LocalDate DEC_4 = LocalDate.of(2026, 12, 4);
    private static final String ALIPAY = "支付宝";
    private static final String WECHAT = "微信";
    private static final String CARD = "招商银行卡";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    @Autowired BillService bills;
    @MockitoSpyBean LedgerBatchInterpreter interpreter;
    @MockitoSpyBean AiModelGateway externalModel;
    @MockitoSpyBean LedgerBatchStore store;
    private String token;
    private int user;
    private int book;
    private JsonNode dialogue;
    private JsonNode turns;
    private int turnIndex;

    @BeforeEach void setup() throws Exception {
        String username = "batch_" + UUID.randomUUID();
        String password = "Integration123!";
        assertEquals(200, form("user/register", null, Map.of("userName", username, "password", password)).path("code").asInt());
        token = form("user/login", null, Map.of("userName", username, "password", password)).path("data").path("token").asText();
        book = getBooks().get(0).path("id").asInt();
        user = db.queryForObject("select user_id from book where id=?", Integer.class, book);
        for (String name : List.of(ALIPAY, WECHAT, CARD)) {
            assertEquals(200, form("asset/asset", token, Map.of("assetName", name, "balance", "10000", "type",
                    "资金", "inTotal", "true", "svg", "wallet")).path("code").asInt());
        }
    }

    static Stream<Arguments> cases() throws Exception {
        JsonNode data = new ObjectMapper().readTree(Path.of("..", "evals", "ledger_parse", "complex_dialogue_cases.json").toFile());
        return StreamSupport.stream(data.spliterator(), false)
                .map(test -> Arguments.of(Named.of(test.path("id").asText(), test)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    @DisabledIfSystemProperty(named = "ledgerBatchLive", matches = "true")
    void acceptance(JsonNode test) throws Exception {
        turns = test.path("turns");
        switch (test.path("id").asText()) {
            case "trip-meals-and-reimbursement" -> trip();
            case "vague-total-and-split-repayments" -> split();
            case "colleague-paid-then-user-settles" -> ownShare();
            case "ambiguous-trip-reference" -> ambiguousTrip();
            case "partial-company-payment-and-rejection" -> partial();
            case "merchant-refund-and-coworker-repayment" -> refund();
            case "own-transfer-and-third-party-repayment" -> transfer();
            case "invoice-face-value-vs-paid" -> invoice();
            case "correct-one-meal-and-change-payer" -> correction();
            case "unknown-company-policy-preserves-drafts" -> missingRule();
            case "duplicate-confirm-after-response-loss" -> duplicate();
            case "reimbursement-lookup-timeout" -> timeout();
            default -> fail("No executable assertions for " + test.path("id").asText());
        }
        assertEquals(turns.size(), turnIndex);
        verifyNoInteractions(externalModel);
    }

    @Test
    @DisabledIfSystemProperty(named = "ledgerBatchLive", matches = "true")
    void localDemoCanBeUsedWithoutReplacingItsInterpreter() throws Exception {
        JsonNode initial = send("昨天午饭我用支付宝付了126，小李微信转回40，午饭剩下86已提交公司报销还没到账，晚饭小王付的。", null);
        dialogue = initial;
        assertEquals(4, initial.path("items").size());
        field(0, "amount", "126"); field(1, "amount", "40"); field(2, "amount", "86");
        assertFalse(initial.path("ready").asBoolean());
        JsonNode ready = send("晚饭我该出45，之后再给小王。", initial);
        dialogue = ready;
        assertTrue(ready.path("ready").asBoolean(), ready.toPrettyString());
        field(3, "amount", "45");
        assertEquals(2, save(ready).path("newBills").asInt());
        redis.delete("ledger:batch:" + user + ":" + book + ":" + ready.path("sessionId").asText());
        JsonNode next = send("午饭报销86元到账招商银行卡了。", null);
        assertTrue(next.path("ready").asBoolean(), next.toPrettyString());
        assertEquals(1, save(next).path("newBills").asInt());
        assertEquals(1, pendingCount());
        verifyNoInteractions(externalModel);
    }

    static Stream<Arguments> liveCases() throws Exception {
        JsonNode data = new ObjectMapper().readTree(Path.of("..", "evals", "ledger_parse", "complex_dialogue_cases.json").toFile());
        return IntStream.rangeClosed(1, 2).boxed().flatMap(round -> StreamSupport.stream(data.spliterator(), false)
                .map(test -> Arguments.of(Named.of(test.path("id").asText() + " / " + round, test), round)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("liveCases")
    @EnabledIfSystemProperty(named = "ledgerBatchLive", matches = "true")
    void liveEvaluation(JsonNode test, int round) throws Exception {
        String scenario = test.path("id").asText();
        seedLiveScenario(scenario);
        JsonNode active = null;
        var report = json.createObjectNode();
        report.put("case", scenario).put("round", round)
                .put("today", LocalDate.now(ZoneId.of("Asia/Shanghai")).toString());
        var records = report.putArray("turns");
        int index = 0;
        for (JsonNode turn : test.path("turns")) {
            var record = records.addObject().put("turn", ++index);
            int before = billCount();
            var beforeBalances = balances();
            long started = System.nanoTime();
            if (turn.hasNonNull("text")) {
                if (scenario.equals("colleague-paid-then-user-settles") && index == 2) active = null;
                String message = turn.get("text").asText();
                record.put("text", message);
                var request = new HashMap<String, Object>(Map.of("bookId", book, "text", message));
                if (active != null) {
                    request.put("sessionId", active.path("sessionId").asText());
                    request.put("revision", active.path("revision").asInt());
                }
                JsonNode response = postJson("ai/batch/turn", request);
                record.set("response", response);
                if (response.path("code").asInt() == 200) active = response.path("data");
                record.put("balancesUnchanged", beforeBalances.equals(balances()));
            } else {
                String action = turn.path("action").asText();
                record.put("action", action);
                if (active != null) {
                    JsonNode response = confirmResponse(active);
                    record.set("response", response);
                    if ("confirm_with_lost_response".equals(action)) {
                        redis.delete("ledger:batch:" + user + ":" + book + ":" + active.path("sessionId").asText());
                    } else if (response.path("code").asInt() == 200) active = null;
                }
            }
            record.put("newBills", billCount() - before).put("expectedNewBills", turn.path("newBills").asInt())
                    .put("latencyMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }
        long calls = mockingDetails(externalModel).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("complete")).count();
        report.put("modelCalls", calls);
        Path directory = Path.of(System.getProperty("ledgerBatchReportDir", "../output/ledger-batch-live"));
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(scenario + "-round-" + round + ".json"),
                json.writerWithDefaultPrettyPrinter().writeValueAsString(report));
    }

    private void seedLiveScenario(String scenario) throws Exception {
        switch (scenario) {
            case "colleague-paid-then-user-settles" -> pending(PAYABLE, "聚餐晚饭", "小王", "42", DEC_4, null);
            case "ambiguous-trip-reference" -> {
                pending(CLAIM, "上海午餐", "公司", "86", DEC_4.minusDays(3), null);
                pending(CLAIM, "杭州午餐", "公司", "86", DEC_4.minusDays(1), null);
                form("book/book", token, Map.of("title", "隔离账本", "beginDate", "1"));
                int other = db.queryForObject("select id from book where title='隔离账本' and user_id=?", Integer.class, user);
                insertPending(other, CLAIM, "外部午餐", "公司", "86", DEC_4, null);
            }
            case "partial-company-payment-and-rejection" ->
                    pending(CLAIM, "差旅打车", "公司", "86", DEC_4, original("打车", "86"));
            case "merchant-refund-and-coworker-repayment" -> {
                original("火车票", "220");
                pending(RECEIVABLE, "午饭待收", "小李", "40", DEC_4, original("午饭垫付", "90"));
            }
            case "own-transfer-and-third-party-repayment" ->
                    pending(RECEIVABLE, "车费待收", "小张", "30", DEC_4, original("车费", "100"));
            case "reimbursement-lookup-timeout" -> {
                pending(CLAIM, "高铁票报销", "公司", "180", DEC_4, original("高铁票", "180"));
                doThrow(new QueryTimeoutException("simulated")).doCallRealMethod().when(store).pending(user, book);
            }
            default -> { /* Empty synthetic ledger. */ }
        }
    }

    private void trip() throws Exception {
        turn(expense("午饭", "126", ALIPAY), change(REPAYMENT, "午饭分摊", "40", null, WECHAT, "小李", "午饭", null),
                claim("午饭报销", "86", "午饭", true), change(PAYABLE, "晚饭待付", null, null, null, "小王", null, null));
        assertEquals(4, dialogue.path("items").size());
        field(3, "person", "小王"); field(0, "date", "2026-12-04");
        assertFalse(dialogue.path("ready").asBoolean());
        turn(edit(4, "45", null, null, null));
        assertMoney("86", dialogue.path("totals").path("net"));
        assertMoney("45", dialogue.path("totals").path("pendingOut"));
        assertMoney("86", dialogue.path("totals").path("pendingIn"));
        assertEquals(2, confirm().path("newBills").asInt());
        assertEquals(2, pendingCount());
        assertEquals(2, db.queryForObject("select count(*) from ledger_batch_entry where book_id=? and origin_pay_id is not null", Integer.class, book));
        assertBalance(ALIPAY, "9874"); assertBalance(WECHAT, "10040");
    }

    private void split() throws Exception {
        turn(expense("午饭", null, ALIPAY), change(REPAYMENT, "第一次还款", "20", null, ALIPAY, "小李", "午饭", null),
                change(RECEIVABLE, "午饭待收", "15", null, null, "小李", "午饭", null),
                change(RECEIVABLE, "午饭待收", "20", null, null, "小周", "午饭", null));
        assertTrue(entry(0).path("amount").isNull());
        assertFalse(dialogue.path("ready").asBoolean());
        turn(edit(1, "78", null, null, null), remove(3),
                change(REPAYMENT, "第二次还款", "15", null, ALIPAY, "小李", "午饭", null));
        assertMoney("43", dialogue.path("totals").path("net"));
        assertMoney("20", dialogue.path("totals").path("pendingIn"));
        confirm();
        assertEquals(1, pendingCount());
        assertBalance(ALIPAY, "9957");
    }

    private void ownShare() throws Exception {
        String id = pending(PAYABLE, "聚餐晚饭", "小王", "42", DEC_4, null);
        turn(new Plan(List.of(), null, "小王", null));
        assertMoney("42", dialogue.path("pending").get(0).path("remaining"));
        assertEquals(0, billCount());
        dialogue = null;
        turn(change(SHARE_PAYMENT, "支付小王个人份额", "42", WECHAT, null, "小王", null, "小王"));
        assertEquals(id, item(0).path("target").path("id").asText());
        confirm();
        assertMoney("42", pendingValue(id, "paid"));
        assertBalance(WECHAT, "9958");
    }

    private void ambiguousTrip() throws Exception {
        String shanghai = pending(CLAIM, "上海午餐", "公司", "86", DEC_4.minusDays(3), null);
        String hangzhou = pending(CLAIM, "杭州午餐", "公司", "86", DEC_4.minusDays(1), null);
        form("book/book", token, Map.of("title", "隔离账本", "beginDate", "1"));
        int otherBook = db.queryForObject("select id from book where title='隔离账本' and user_id=?", Integer.class, user);
        insertPending(otherBook, CLAIM, "外部午餐", "公司", "86", DEC_4, null);
        turn(change(REIMBURSEMENT, "午餐报销到账", "86", null, CARD, "公司", null, "午餐"));
        assertEquals(2, item(0).path("candidates").size());
        assertFalse(dialogue.path("ready").asBoolean());
        turn(edit(1, null, null, null, "杭州 12月3日"));
        assertEquals(hangzhou, item(0).path("target").path("id").asText());
        field(0, "inAccount", CARD);
        confirm();
        assertMoney("86", pendingValue(hangzhou, "paid"));
        assertMoney("0", pendingValue(shanghai, "paid"));
    }

    private void partial() throws Exception {
        String id = pending(CLAIM, "差旅打车", "公司", "86", DEC_4, original("打车", "86"));
        turn(change(REIMBURSEMENT, "打车报销到账", "60", null, CARD, "公司", null, "打车"));
        confirm();
        assertMoney("60", pendingValue(id, "paid"));
        dialogue = null;
        turn(change(REJECTION, "打车余款驳回", "26", null, null, "公司", null, "打车"));
        confirm();
        assertMoney("26", pendingValue(id, "rejected"));
        assertEquals(0, pendingCount());
        assertBalance(CARD, "10060");
    }

    private void refund() throws Exception {
        int ticket = original("火车票", "220");
        int meal = original("午饭垫付", "90");
        String id = pending(RECEIVABLE, "午饭待收", "小李", "40", DEC_4, meal);
        turn(new Plan(List.of(change(REFUND, "车票退款", "50", null, ALIPAY, null, null, "火车票"),
                change(REPAYMENT, "午饭回款", "40", null, WECHAT, "小李", null, "小李")), "退款怎么记？", null, null));
        assertEquals("refund-origin", dialogue.path("sources").get(0).path("id").asText());
        assertEquals(ticket, item(0).path("target").path("originPayId").asInt());
        turn(edit(2, null, null, null, "小李 午饭"));
        var saved = confirm();
        assertEquals(2, saved.path("newBills").asInt());
        assertEquals(ticket, db.queryForObject("select pay_bill_id from refund_bill where book_id=?", Integer.class, book));
        assertMoney("40", pendingValue(id, "paid"));
        assertMoney("170", decimal(store.refundable(book).stream().filter(row -> row.id() == ticket).findFirst().orElseThrow().remaining()));
    }

    private void transfer() throws Exception {
        pending(RECEIVABLE, "车费待收", "小张", "30", DEC_4, original("车费", "100"));
        var transfer = new Change(null, false, TRANSFER, "账户互转", null, DEC_4, bd("200"), null, CARD,
                ALIPAY, bd("2.50"), null, null, null);
        turn(new Plan(List.of(transfer, change(REPAYMENT, "车费回款", "30", null, WECHAT, "小张", null, "车费")),
                "转账手续费怎么扣？", null, null));
        assertEquals("transfer-fee", dialogue.path("sources").get(0).path("id").asText());
        assertTrue(dialogue.path("message").asText().contains("197.50"));
        confirm();
        assertBalance(CARD, "9800"); assertBalance(ALIPAY, "10097.50"); assertBalance(WECHAT, "10030");
    }

    private void invoice() throws Exception {
        var hotel = new Change(null, false, EXPENSE, "酒店", null, DEC_4, bd("480"), bd("500"),
                CARD, null, null, null, null, null);
        turn(hotel, claim("酒店报销", "400", "酒店", false));
        turn(new Change(1, false, null, null, null, DEC_4.plusDays(1), null, null, null, null, null, null, null, null));
        field(0, "amount", "480"); field(0, "invoiceAmount", "500"); field(0, "date", "2026-12-05");
        assertFalse(entry(1).path("submitted").asBoolean(true));
        confirm();
        assertBalance(CARD, "9520");
        assertEquals(0, db.queryForObject("select submitted from ledger_settlement where book_id=?", Integer.class, book));
    }

    private void correction() throws Exception {
        turn(expense("午饭", "86", WECHAT), expense("晚饭", "52", ALIPAY));
        assertEquals(2, dialogue.path("items").size());
        JsonNode previous = dialogue;
        turn(edit(1, "68", null, null, null), remove(2));
        assertEquals(1, dialogue.path("items").size());
        field(0, "outAccount", WECHAT); field(0, "amount", "68");
        assertEquals(422, confirmResponse(previous).path("code").asInt());
        confirm();
        assertBalance(WECHAT, "9932"); assertBalance(ALIPAY, "10000");
    }

    private void missingRule() throws Exception {
        turn(expense("打车", "40", ALIPAY), expense("酒店", "380", null));
        turn(new Plan(List.of(), "公司酒店超过300还能报吗？", null, null));
        assertTrue(dialogue.path("sources").isEmpty());
        assertTrue(dialogue.path("message").asText().contains("请提供"));
        assertTrue(Arrays.asList(tools()).contains("RETRIEVE_RULES"));
        field(0, "amount", "40"); field(1, "amount", "380");
        turn(edit(2, null, CARD, null, null));
        assertEquals(2, confirm().path("newBills").asInt());
        assertEquals(0, pendingCount());
        assertBalance(ALIPAY, "9960"); assertBalance(CARD, "9620");
    }

    private void duplicate() throws Exception {
        turn(expense("午饭", "60", ALIPAY), change(REPAYMENT, "午饭回款", "20", null, WECHAT, "小李", "午饭", null));
        confirm();
        redis.delete("ledger:batch:" + user + ":" + book + ":" + dialogue.path("sessionId").asText());
        var retry = confirm();
        assertTrue(retry.path("alreadySaved").asBoolean());
        assertEquals(2, retry.path("newBills").asInt());
        assertBalance(ALIPAY, "9940"); assertBalance(WECHAT, "10020");
    }

    private void timeout() throws Exception {
        pending(CLAIM, "高铁票报销", "公司", "180", DEC_4, original("高铁票", "180"));
        doThrow(new QueryTimeoutException("simulated")).doCallRealMethod().when(store).pending(user, book);
        turn(change(REIMBURSEMENT, "高铁报销到账", "180", null, CARD, "公司", null, "高铁"));
        assertTrue(Arrays.asList(tools()).contains("LOOKUP_TIMEOUT"));
        assertFalse(dialogue.path("ready").asBoolean());
        assertEquals(422, confirmResponse(dialogue).path("code").asInt());
        turn(Plan.empty());
        assertTrue(dialogue.path("ready").asBoolean(), dialogue.toPrettyString());
        field(0, "amount", "180"); field(0, "inAccount", CARD);
        assertNotNull(item(0).path("target").path("id").asText(null));
        confirm();
        assertBalance(CARD, "10180");
    }

    private JsonNode turn(Change... changes) throws Exception { return turn(new Plan(List.of(changes), null, null, null)); }
    private JsonNode turn(Plan proposal) throws Exception {
        var turn = turns.get(turnIndex++);
        String text = turn.path("text").asText();
        assertFalse(text.isBlank());
        doReturn(proposal).when(interpreter).interpret(eq(text), anyList(), any(LocalDate.class));
        var before = balances();
        int count = billCount();
        dialogue = send(text, dialogue);
        assertEquals(turn.path("newBills").asInt(), billCount() - count);
        assertEquals(before, balances());
        return dialogue;
    }
    private JsonNode send(String text, JsonNode previous) throws Exception {
        var parameters = new HashMap<String, Object>(Map.of("bookId", book, "text", text));
        if (previous != null) {
            parameters.put("sessionId", previous.path("sessionId").asText());
            parameters.put("revision", previous.path("revision").asInt());
        }
        return success(postJson("ai/batch/turn", parameters));
    }
    private JsonNode confirm() throws Exception {
        var turn = turns.get(turnIndex++);
        assertTrue(turn.has("action"));
        int count = billCount();
        JsonNode result = save(dialogue);
        assertEquals(turn.path("newBills").asInt(), billCount() - count);
        return result;
    }
    private JsonNode save(JsonNode previous) throws Exception { return success(confirmResponse(previous)); }
    private JsonNode confirmResponse(JsonNode previous) throws Exception {
        return postJson("ai/batch/confirm", Map.of("bookId", book, "sessionId", previous.path("sessionId").asText(),
                "revision", previous.path("revision").asInt()));
    }
    private JsonNode success(JsonNode response) {
        assertEquals(200, response.path("code").asInt(), response.toPrettyString());
        return response.path("data");
    }
    private JsonNode item(int index) { return dialogue.path("items").get(index); }
    private JsonNode entry(int index) { return item(index).path("entry"); }
    private void field(int index, String key, String value) {
        JsonNode field = entry(index).path(key);
        if (field.isNumber()) assertMoney(value, field);
        else assertEquals(value, field.asText());
    }
    private String[] tools() { return json.convertValue(dialogue.path("tools"), String[].class); }

    private static Change change(LedgerBatchDialogue.Kind kind, String label, String amount, String out, String in,
                                 String person, String origin, String reference) {
        return new Change(null, false, kind, label, person, DEC_4, bd(amount), null, out, in, null, origin, reference, null);
    }
    private static Change expense(String label, String amount, String account) {
        return change(EXPENSE, label, amount, account, null, null, null, null);
    }
    private static Change claim(String label, String amount, String origin, boolean submitted) {
        return new Change(null, false, CLAIM, label, "公司", DEC_4, bd(amount), null, null, null, null, origin, null, submitted);
    }
    private static Change edit(int row, String amount, String out, String in, String reference) {
        return new Change(row, false, null, null, null, null, bd(amount), null, out, in, null, null, reference, null);
    }
    private static Change remove(int row) {
        return new Change(row, true, null, null, null, null, null, null, null, null, null, null, null, null);
    }
    private static BigDecimal bd(String value) { return value == null ? null : new BigDecimal(value); }
    private JsonNode decimal(BigDecimal value) { return json.getNodeFactory().numberNode(value); }
    private static void assertMoney(String expected, JsonNode actual) {
        assertTrue(actual.isNumber(), actual.toString());
        assertEquals(0, new BigDecimal(expected).compareTo(actual.decimalValue()), "expected " + expected + ", got " + actual);
    }
    private void assertBalance(String account, String amount) {
        assertMoney(amount, decimal(db.queryForObject("select balance from asset where user_id=? and asset_name=?",
                BigDecimal.class, user, account)));
    }
    private List<BigDecimal> balances() {
        return db.queryForList("select balance from asset where user_id=? order by id", BigDecimal.class, user);
    }
    private String pending(LedgerBatchDialogue.Kind kind, String label, String person, String amount, LocalDate date, Integer origin) {
        return insertPending(book, kind, label, person, amount, date, origin);
    }
    private String insertPending(int targetBook, LedgerBatchDialogue.Kind kind, String label, String person, String amount, LocalDate date, Integer origin) {
        String id = UUID.randomUUID().toString();
        db.update("insert into ledger_settlement(id,user_id,book_id,kind,label,person,event_date,amount,origin_pay_id) values(?,?,?,?,?,?,?,?,?)",
                id, user, targetBook, kind.name(), label, person, Date.valueOf(date), bd(amount), origin);
        return id;
    }
    private int original(String label, String amount) {
        Integer asset = db.queryForObject("select id from asset where user_id=? and asset_name='支付宝'", Integer.class, user);
        Integer category = db.queryForObject("select min(id) from bill_category where book_id=? and type='支出'", Integer.class, book);
        return bills.addBill(book, null, asset, null, category, BillType.支出, bd(amount), null, Timestamp.valueOf(DEC_4.atTime(12, 0)), label, false, null);
    }
    private JsonNode pendingValue(String id, String column) {
        return decimal(db.queryForObject("select " + column + " from ledger_settlement where id=?", BigDecimal.class, id));
    }
    private int pendingCount() {
        return db.queryForObject("select count(*) from ledger_settlement where book_id=? and amount>paid+rejected", Integer.class, book);
    }
    private int billCount() {
        return db.queryForObject("""
                select (select count(*) from pay_bill where book_id=?)+(select count(*) from income_bill where book_id=?)
                      +(select count(*) from transfer_bill where book_id=?)+(select count(*) from refund_bill where book_id=?)
                """, Integer.class, book, book, book, book);
    }
    private JsonNode getBooks() throws Exception {
        return json.readTree(mvc.perform(get("/api/book/all").header("Authorization", "Bearer " + token)).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data").path("bookList");
    }
    private JsonNode postJson(String path, Object value) throws Exception {
        return json.readTree(mvc.perform(post("/api/" + path).header("Authorization", "Bearer " + token)
                .contentType("application/json").content(json.writeValueAsBytes(value))).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
    private JsonNode form(String path, String auth, Map<String, String> fields) throws Exception {
        var request = post("/api/" + path);
        if (auth != null) request.header("Authorization", "Bearer " + auth);
        fields.forEach(request::param);
        return json.readTree(mvc.perform(request).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }
}
