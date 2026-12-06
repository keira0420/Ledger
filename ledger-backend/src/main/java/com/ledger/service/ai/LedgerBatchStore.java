package com.ledger.service.ai;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import com.ledger.service.excep.common.ParamsException;

import java.math.BigDecimal;
import java.sql.Date;
import java.time.LocalDate;
import java.util.List;

@Repository
@RequiredArgsConstructor
class LedgerBatchStore {
    record Pending(String id, LedgerBatchDialogue.Kind kind, String label, String person, LocalDate date,
                   BigDecimal amount, BigDecimal paid, BigDecimal rejected, boolean submitted, Integer originPayId) {
        BigDecimal remaining() { return amount.subtract(paid).subtract(rejected); }
    }
    record Expense(int id, String label, LocalDate date, BigDecimal remaining) {}
    record Saved(int revision, String json) {}

    private final JdbcTemplate db;

    List<Pending> pending(int user, int book) {
        return db.query("""
                select id, kind, label, person, event_date, amount, paid, rejected, submitted, origin_pay_id
                from ledger_settlement where user_id=? and book_id=? and amount>paid+rejected
                order by event_date desc, id
                """, (row, n) -> new Pending(row.getString("id"), LedgerBatchDialogue.Kind.valueOf(row.getString("kind")),
                row.getString("label"), row.getString("person"), row.getObject("event_date", LocalDate.class),
                row.getBigDecimal("amount"), row.getBigDecimal("paid"), row.getBigDecimal("rejected"),
                row.getBoolean("submitted"), row.getObject("origin_pay_id", Integer.class)), user, book);
    }

    List<Expense> refundable(int book) {
        return db.query("""
                select p.id, coalesce(nullif(p.remark,''), c.bill_category_name, '支出') label,
                       date(p.bill_time) event_date, p.amount-coalesce(sum(r.amount),0) remaining
                from pay_bill p left join refund_bill r on r.pay_bill_id=p.id
                left join bill_category c on c.id=p.bill_category_id
                where p.book_id=? and p.bill_time is not null
                group by p.id, p.remark, c.bill_category_name, p.bill_time, p.amount
                having remaining>0 order by event_date desc, p.id desc
                """, (row, n) -> new Expense(row.getInt("id"), row.getString("label"),
                row.getObject("event_date", LocalDate.class), row.getBigDecimal("remaining")), book);
    }

    Saved saved(int user, int book, String session) {
        return db.query("select revision, result_json from ledger_batch_confirmation where user_id=? and book_id=? and session_id=?",
                (row, n) -> new Saved(row.getInt(1), row.getString(2)), user, book, session).stream().findFirst().orElse(null);
    }

    void save(int user, int book, String session, int revision, String result) {
        db.update("insert into ledger_batch_confirmation (user_id, book_id, session_id, revision, result_json) values (?,?,?,?,?)",
                user, book, session, revision, result);
    }

    void insertPending(int user, int book, LedgerBatchDialogue.Entry entry, Integer origin) {
        db.update("""
                insert into ledger_settlement
                (id,user_id,book_id,kind,label,person,event_date,amount,submitted,origin_pay_id) values (?,?,?,?,?,?,?,?,?,?)
                """, entry.id(), user, book, entry.kind().name(), entry.label(), entry.person(), Date.valueOf(entry.date()),
                entry.amount(), !Boolean.FALSE.equals(entry.submitted()), origin);
    }

    void settle(int user, int book, String id, BigDecimal amount, boolean rejected) {
        int updated = db.update(rejected ? """
                update ledger_settlement set rejected=rejected+? where id=? and user_id=? and book_id=? and amount-paid-rejected>=?
                """ : """
                update ledger_settlement set paid=paid+? where id=? and user_id=? and book_id=? and amount-paid-rejected>=?
                """, amount, id, user, book, amount);
        if (updated != 1) throw new ParamsException("原事项剩余金额已变化，请重新核对。");
    }

    void addEntry(int user, int book, String session, LedgerBatchDialogue.Entry entry, Integer billId,
                  Integer origin, String settlement) {
        db.update("""
                insert into ledger_batch_entry
                (user_id,book_id,session_id,entry_id,kind,bill_id,origin_pay_id,settlement_id,invoice_amount)
                values (?,?,?,?,?,?,?,?,?)
                """, user, book, session, entry.id(), entry.kind().name(), billId, origin, settlement, entry.invoiceAmount());
    }
}
