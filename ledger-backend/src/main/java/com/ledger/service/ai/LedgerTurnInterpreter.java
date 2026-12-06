package com.ledger.service.ai;

import com.ledger.entity.Asset;
import com.ledger.entity.BillCategory;
import com.ledger.service.excep.common.ParamsException;
import com.ledger.type.BillType;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LedgerTurnInterpreter {
    private static final String DIGITS = "零〇一二两三四五六七八九";
    private static final String DIGIT = "[0-9" + DIGITS + "]";
    private static final String NUMBER = "(?:\\d+(?:,\\d{3})*(?:\\.\\d+)?|[" + DIGITS
            + "十百千万亿]+(?:点[" + DIGITS + "]+)?)";
    private static final String MONEY = "[-−负]?" + NUMBER + "(?:[元块](?:钱)?(?:"
            + DIGIT + "(?:(?:[角毛](?:" + DIGIT + "分)?)|分)?)?|[角毛](?:" + DIGIT + "分)?|分)?";
    private static final Pattern MONEY_TOKEN = Pattern.compile("(?<![\\d.,])(" + MONEY + ")(?![\\d.])");
    private static final Pattern STANDALONE = Pattern.compile("^(" + MONEY + ")[。！？!]?$");
    private static final Pattern LABELED = Pattern.compile(
            "(?:金额|花费|花了|支付了|付了|扣了|改成|改为)(?:更正为|改成|改为|调整为|是|为|[:：])?(" + MONEY + ")(?![\\d.])");
    private static final Pattern FEE = Pattern.compile("手续费(?:改成|改为|是|为|收了|收取|[:：])?(" + MONEY + ")(?![\\d.])");
    private static final Pattern FEE_FREE = Pattern.compile("免手续费|没有手续费|无手续费");
    private static final Pattern CORRECTION = Pattern.compile("说错了|改用|实际用|换成|更正为|改成|改为|实际是|应该是");
    private static final Pattern ACCOUNT_WORD = Pattern.compile("银行卡|储蓄卡|信用卡|支付宝|微信|现金|账户");
    private static final Pattern DENIED_ACCOUNT = Pattern.compile("(?:不是(?:用)?|不用|没用|别用|不要用|别记到|排除)$");
    private static final Pattern MEAL = Pattern.compile("早饭|早餐|午餐|午饭|晚餐|晚饭|吃饭|吃了饭|聚餐|三餐");
    private static final BigDecimal MAX_MONEY = new BigDecimal("99999999.99");

    record Slots(BigDecimal amount, BigDecimal fee, Integer outAssetId, Integer inAssetId,
                 Integer categoryId, LocalDateTime billTime) {
        static Slots empty(LocalDateTime now) {
            return new Slots(null, BigDecimal.ZERO, null, null, null, now);
        }
    }

    private record Accounts(Integer out, Integer in) {}
    private record Mention(Asset asset, int start, int end) {}
    private record Amounts(BigDecimal amount, BigDecimal fee) {}

    Slots apply(Slots old, BillType type, String input, List<Asset> assets, List<BillCategory> categories) {
        String text = normalized(input);
        Accounts accounts = resolveAccounts(old, type, text, assets);
        Amounts amounts = resolveMoney(old, type, text);
        if (type == BillType.转账 && amounts.amount() != null && amounts.fee().compareTo(amounts.amount()) > 0) {
            throw new ParamsException("手续费不能大于转账金额，请重新填写。");
        }
        Integer category = resolveCategory(old, type, text, categories);
        return new Slots(amounts.amount(), amounts.fee(), accounts.out(), accounts.in(), category, old.billTime());
    }

    private Accounts resolveAccounts(Slots old, BillType type, String text, List<Asset> assets) {
        String candidate = accountCorrection(text);
        List<Mention> possible = mentions(candidate, assets);
        List<Mention> mentions = possible.stream().filter(match ->
                !DENIED_ACCOUNT.matcher(candidate.substring(0, match.start())).find()).toList();
        if (mentions.isEmpty()) {
            if (!possible.isEmpty()) {
                throw new ParamsException("请回复实际使用的账户，系统不会选用你排除的账户。");
            }
            if (!candidate.equals(text) && ACCOUNT_WORD.matcher(candidate).find()) {
                throw new ParamsException("没找到这个账户，请输入账本中已有账户的名称。");
            }
            return new Accounts(old.outAssetId(), old.inAssetId());
        }
        List<Integer> ids = mentions.stream().map(mention -> mention.asset().getId()).distinct().toList();
        if (type != BillType.转账) {
            if (ids.size() != 1) throw new ParamsException("这句话里有多个账户，请只回复本笔使用的账户。");
            return type == BillType.支出 ? new Accounts(ids.getFirst(), null) : new Accounts(null, ids.getFirst());
        }
        // Use the full turn for an explicit transfer so "从" and "到" stay in context.
        if (mentions.size() == 2 && mentions.get(0).end() <= mentions.get(1).start()
                && candidate.substring(mentions.get(0).end(), mentions.get(1).start()).matches(".*[到往至].*")) {
            return transferAccounts(mentions.get(0).asset().getId(), mentions.get(1).asset().getId());
        }
        if (ids.size() != 1) throw new ParamsException("请用「从某账户转到某账户」说明转账方向。");
        boolean out = text.contains("转出") || candidate.startsWith("从");
        boolean in = text.contains("转入") || candidate.startsWith("到");
        if (out != in) {
            return out ? transferAccounts(ids.getFirst(), old.inAssetId()) : transferAccounts(old.outAssetId(), ids.getFirst());
        }
        if (old.outAssetId() == null) return transferAccounts(ids.getFirst(), old.inAssetId());
        if (old.inAssetId() == null) return transferAccounts(old.outAssetId(), ids.getFirst());
        throw new ParamsException("请说明要更正的是转出账户还是转入账户。");
    }

    private Accounts transferAccounts(Integer out, Integer in) {
        if (out != null && out.equals(in)) throw new ParamsException("转出和转入必须是两个不同账户。");
        return new Accounts(out, in);
    }

    private static String accountCorrection(String text) {
        int start = 0;
        Matcher match = CORRECTION.matcher(text);
        while (match.find()) start = match.end();
        if (start == 0 && text.startsWith("不是") && text.contains(",是")) start = text.lastIndexOf(",是") + 2;
        return text.substring(start);
    }

    private static List<Mention> mentions(String text, List<Asset> assets) {
        List<Mention> result = new ArrayList<>();
        for (Asset asset : assets) {
            String name = normalized(asset.getAssetName());
            if (name.isEmpty()) continue;
            for (int start = text.indexOf(name); start >= 0; start = text.indexOf(name, start + name.length())) {
                result.add(new Mention(asset, start, start + name.length()));
            }
        }
        return result.stream().filter(current -> result.stream().noneMatch(other ->
                        other.start() <= current.start() && other.end() >= current.end()
                                && other.end() - other.start() > current.end() - current.start()))
                .sorted(Comparator.comparingInt(Mention::start)).toList();
    }

    private Amounts resolveMoney(Slots old, BillType type, String text) {
        BigDecimal fee = old.fee();
        String principalText = text;
        if (type == BillType.转账) {
            Matcher feeMatcher = FEE.matcher(text);
            Matcher free = FEE_FREE.matcher(text);
            if (free.find()) {
                fee = BigDecimal.ZERO;
                principalText = free.replaceAll("");
            } else if (feeMatcher.find()) {
                fee = checkedMoney(feeMatcher.group(1), true);
                if (feeMatcher.find()) throw new ParamsException("请只提供一个手续费金额。");
                principalText = feeMatcher.replaceAll("");
            } else if (text.contains("手续费")) {
                throw new ParamsException("请说明手续费金额，免手续费可回复「手续费为零」。");
            }
        }
        Matcher standalone = STANDALONE.matcher(principalText);
        if (standalone.matches()) return new Amounts(checkedMoney(standalone.group(1), false), fee);
        Matcher currency = MONEY_TOKEN.matcher(principalText);
        List<String> tokens = new ArrayList<>();
        while (currency.find()) {
            String token = currency.group(1);
            if (token.matches(".*[元块角毛分].*")) tokens.add(token);
        }
        if (tokens.size() > 1) throw new ParamsException("这句话有多个金额，请只回复本笔金额。");
        if (tokens.size() == 1) return new Amounts(checkedMoney(tokens.getFirst(), false), fee);
        Matcher labeled = LABELED.matcher(principalText);
        BigDecimal amount = labeled.find() ? checkedMoney(labeled.group(1), false) : old.amount();
        return new Amounts(amount, fee);
    }

    private Integer resolveCategory(Slots old, BillType type, String text, List<BillCategory> categories) {
        if (type == BillType.转账) return null;
        String name = null;
        if (type == BillType.支出 && MEAL.matcher(text).find()) name = "三餐";
        if (type == BillType.收入 && (text.contains("工资") || text.contains("薪资"))) name = "工资";
        for (BillCategory category : categories) {
            if (text.contains("分类" + normalized(category.getBillCategoryName()))
                    || text.contains("分类改成" + normalized(category.getBillCategoryName()))
                    || text.contains("分类为" + normalized(category.getBillCategoryName()))
                    || Objects.equals(category.getBillCategoryName(), name)) {
                return category.getId();
            }
        }
        return old.categoryId();
    }

    private static BigDecimal checkedMoney(String token, boolean allowZero) {
        boolean negative = token.startsWith("-") || token.startsWith("−") || token.startsWith("负");
        if (negative) throw new ParamsException("金额不能为负数。");
        BigDecimal value = moneyValue(token);
        if (value.scale() > 2 || value.compareTo(MAX_MONEY) > 0 || (!allowZero && value.signum() == 0)) {
            throw new ParamsException("请输入有效金额，最多两位小数。");
        }
        return value.setScale(2);
    }

    private static BigDecimal moneyValue(String token) {
        int unit = Math.max(token.indexOf('元'), token.indexOf('块'));
        if (unit >= 0) {
            BigDecimal amount = numberValue(token.substring(0, unit));
            return amount.add(fraction(token.substring(unit + 1).replace("钱", "")));
        }
        return token.matches(".*[角毛分].*") ? fraction(token) : numberValue(token);
    }

    private static BigDecimal fraction(String fraction) {
        if (fraction.isEmpty()) return BigDecimal.ZERO;
        int jiao = Math.max(fraction.indexOf('角'), fraction.indexOf('毛'));
        if (jiao >= 0) {
            BigDecimal amount = numberValue(fraction.substring(0, jiao)).movePointLeft(1);
            String cents = fraction.substring(jiao + 1);
            return cents.isEmpty() ? amount : amount.add(numberValue(cents.replace("分", "")).movePointLeft(2));
        }
        return fraction.endsWith("分") ? numberValue(fraction.replace("分", "")).movePointLeft(2)
                : numberValue(fraction).movePointLeft(1);
    }

    private static BigDecimal numberValue(String value) {
        if (Character.isDigit(value.charAt(0))) return new BigDecimal(value.replace(",", ""));
        String[] parts = value.split("点", 2);
        if (parts[0].chars().allMatch(symbol -> DIGITS.indexOf(symbol) >= 0)) {
            return new BigDecimal(chineseDigits(parts[0]) + (parts.length == 2 ? "." + chineseDigits(parts[1]) : ""));
        }
        long total = 0, section = 0, digit = 0;
        for (char symbol : parts[0].toCharArray()) {
            switch (symbol) {
                case '十', '百', '千' -> {
                    int unit = symbol == '十' ? 10 : symbol == '百' ? 100 : 1000;
                    section += (digit == 0 ? 1 : digit) * unit;
                    digit = 0;
                }
                case '万', '亿' -> {
                    long unit = symbol == '万' ? 10_000 : 100_000_000;
                    total += (section + digit) * unit;
                    section = digit = 0;
                }
                default -> digit = chineseDigit(symbol);
            }
        }
        if (parts.length == 1) return BigDecimal.valueOf(total + section + digit);
        return new BigDecimal((total + section + digit) + "." + chineseDigits(parts[1]));
    }

    private static String chineseDigits(String value) {
        var result = new StringBuilder();
        for (char symbol : value.toCharArray()) result.append(chineseDigit(symbol));
        return result.toString();
    }

    private static int chineseDigit(char digit) {
        return digit == '两' ? 2 : "零一二三四五六七八九".indexOf(digit == '〇' ? '零' : digit);
    }

    private static String normalized(String text) {
        return text == null ? "" : Normalizer.normalize(text, Normalizer.Form.NFKC)
                .replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }
}
