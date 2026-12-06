package com.ledger.service.ai;

import org.springframework.stereotype.Component;
import com.ledger.service.ai.LedgerBatchDialogue.Entry;
import com.ledger.service.ai.LedgerBatchDialogue.Kind;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Local interpretation for the travel demo. The dialogue service consumes the same
 * proposal contract when integration tests replace this component with a simulated model.
 */
@Component
public class LedgerBatchInterpreter {
    public record Change(Integer row, boolean remove, Kind kind, String label, String person, LocalDate date,
                         BigDecimal amount, BigDecimal invoiceAmount, String outAccount, String inAccount,
                         BigDecimal fee, String origin, String reference, Boolean submitted) {}
    public record Plan(List<Change> changes, String ruleQuestion, String summary, String clarification) {
        public static Plan empty() { return new Plan(List.of(), null, null, null); }
    }

    private static final Pattern AMOUNT = Pattern.compile("(?<![\\d.])(\\d+(?:\\.\\d+)?)(?![\\d.])(?=\\s*(?:元|块|，|,|$|还没|已|待|没到账|都))");
    private static final Pattern ACTION_AMOUNT = Pattern.compile("(?:付了?|垫了?|转回(?:了)?|还我|回了|报销|到账|该出|该给|补了?|转给)(?:[^\\d，。；,]{0,8}?)(\\d+(?:\\.\\d+)?)(?![\\d.]|多)");
    private static final Pattern PERSON = Pattern.compile("(?:小|老)[\\p{IsHan}](?=说|后来|付|先|转|微信|支付宝|用|还|垫|了|那|的|\\s|$)");
    private static final List<String> SUBJECTS = List.of("午饭", "晚饭", "早饭", "住宿", "酒店", "高铁票", "火车票", "高铁", "打车", "车费");
    private static final Pattern FOREIGN_PAYER = Pattern.compile("(?:小|老)[\\p{IsHan}](?:替我|给我|先)?(?:付|垫)");

    public Plan interpret(String text, List<Entry> previous, LocalDate today) {
        if (text.contains("重新查") || text.contains("再查一下")) return Plan.empty();
        if (text.contains("待结算") || text.contains("什么状态") || text.contains("还有哪些报销"))
            return new Plan(List.of(), null, "", null);
        if (text.matches(".*(怎么|多少|算吗|能报吗).*") && text.matches(".*(手续费|退款|政策|超过|限额).*"))
            return new Plan(List.of(), text, null, null);

        var changes = new ArrayList<Change>();
        var known = new ArrayList<>(previous);
        String expense = previous.stream().filter(row -> row.kind() == Kind.EXPENSE).reduce((a, b) -> b)
                .map(Entry::label).orElse(null);
        for (String raw : text.split("[，。；;，,\\n]")) {
            String part = raw.strip();
            if (part.isEmpty()) continue;
            LocalDate date = part.contains("前天") ? today.minusDays(2) : part.contains("昨天") ? today.minusDays(1)
                    : part.contains("今天") || part.contains("刚") ? today : null;
            String subject = part.contains("房费") ? "酒店" : SUBJECTS.stream().filter(part::contains).findFirst().orElse(null);
            String account = account(part);
            String person = person(part);
            BigDecimal amount = amount(part);
            Integer expenseRow = subject == null ? null : row(known, Kind.EXPENSE, subject, amount, account);
            if (expenseRow != null && amount == null && part.matches(".*(扣的|付的).*")
                    && (date != null || account != null && known.get(expenseRow - 1).outAccount() == null)) {
                changes.add(new Change(expenseRow, false, null, null, null, date, null, null,
                        account, null, null, null, null, null));
                continue;
            }
            if (part.contains("报销") && part.matches(".*(没到账|未到账|提交|待报|准备报).*")) {
                String origin = expense;
                String label = (subject == null ? (origin == null ? "差旅" : origin) : subject) + "报销";
                changes.add(new Change(null, false, Kind.CLAIM, label, "公司", date, amount, null, null, null, null,
                        origin, null, !part.matches(".*(没提交|未提交|准备报).*")));
                continue;
            }
            if (part.contains("报销") && part.matches(".*(到账|打到|打回|进了|进招商|进微信).*")) {
                changes.add(new Change(null, false, Kind.REIMBURSEMENT, (subject == null ? "公司" : subject) + "报销到账",
                        "公司", date, amount, null, null, account, null, null, subject, null));
                continue;
            }
            if (part.matches(".*(转回|还我|转我).*")) {
                changes.add(new Change(null, false, Kind.REPAYMENT, (subject == null ? "同事" : subject) + "分摊回款",
                        person, date, amount, null, null, account, null, expense, expense == null ? person : null, null));
                continue;
            }
            if (part.contains("转给") && !part.matches(".*(没转|再给|之后|稍后|还没).*")) {
                changes.add(new Change(null, false, Kind.SHARE_PAYMENT, "支付自己的份额", person, date, amount, null,
                        account, null, null, null, person == null ? subject : person, null));
                continue;
            }
            if (FOREIGN_PAYER.matcher(part).find() || part.contains("我该给") || part.contains("我该出")) {
                Integer target = row(known, Kind.PAYABLE, subject, amount, null);
                if (target != null && part.contains("不用给")) changes.add(remove(target));
                else if (!part.contains("不用给")) changes.add(new Change(target, false, Kind.PAYABLE,
                        target == null ? (subject == null ? "分摊" : subject) + "待付" : null,
                        person, date, part.contains("该") ? amount : null, null, null, null, null, null, null, null));
                continue;
            }
            if (part.matches(".*(改成|实际|说错|不是|应该是).*") || (subject == null && (amount != null || account != null)
                    && !part.matches(".*(付|收到|进账|转账|转了).*"))) {
                Integer target = row(known, null, subject, amount, account);
                if (target != null) {
                    Kind kind = known.get(target - 1).kind();
                    boolean incoming = kind == Kind.REPAYMENT || kind == Kind.REIMBURSEMENT || kind == Kind.REFUND;
                    changes.add(new Change(target, false, null, null, null, date, amount, null, incoming ? null : account,
                            incoming ? account : null, null, null, null, null));
                    continue;
                }
            }
            if ((account != null || part.contains("我")) && part.matches(".*(付|垫|花|扣).*")
                    && !part.matches(".*(没付|还没|待付).*")) {
                expense = subject == null ? "差旅支出" : subject;
                changes.add(new Change(null, false, Kind.EXPENSE, expense, null, date, amount, null, account,
                        null, null, null, null, null));
            }
        }
        return changes.isEmpty() ? new Plan(List.of(), null, null, "可以按顺序告诉我垫付、已收回款或待报销的金额和账户。")
                : new Plan(changes, null, null, null);
    }

    private static Integer row(List<Entry> rows, Kind kind, String subject, BigDecimal amount, String account) {
        var matched = new ArrayList<Integer>();
        for (int i = 0; i < rows.size(); i++) {
            Entry entry = rows.get(i);
            if (kind != null && entry.kind() != kind) continue;
            if (subject != null && !entry.label().contains(subject)) continue;
            if (subject == null && kind == null && !((amount != null && entry.amount() == null)
                    || (account != null && entry.outAccount() == null && entry.inAccount() == null))) continue;
            matched.add(i + 1);
        }
        return matched.size() == 1 ? matched.getFirst() : null;
    }

    private static Change remove(int index) {
        return new Change(index, true, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static String person(String text) {
        var match = PERSON.matcher(text);
        return match.find() ? match.group() : null;
    }

    private static String account(String text) {
        if (text.contains("招商银行卡") || text.contains("招行卡")) return "招商银行卡";
        if (text.contains("支付宝")) return "支付宝";
        if (text.contains("微信")) return "微信";
        if (text.contains("现金")) return "现金";
        return null;
    }

    private static BigDecimal amount(String text) {
        if (text.matches(".*\\d+(?:\\.\\d+)?\\s*(?:多|左右|来块).*")) return null;
        var action = ACTION_AMOUNT.matcher(text);
        if (action.find()) return new BigDecimal(action.group(1));
        var plain = AMOUNT.matcher(text);
        return plain.find() ? new BigDecimal(plain.group(1)) : null;
    }
}
