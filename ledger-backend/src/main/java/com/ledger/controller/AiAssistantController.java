package com.ledger.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import com.ledger.mapper.*;
import com.ledger.response.Response;
import com.ledger.response.ai.AiViews.*;
import com.ledger.response.bill.AiParseBillResponse;
import com.ledger.service.AiBillService;
import com.ledger.service.ai.*;
import com.ledger.type.BillType;
import com.ledger.utils.TokenValidator;
import java.util.Map;

@RestController
@RequestMapping("/api/ai")
@RequiredArgsConstructor
public class AiAssistantController extends BaseController {
    private final AiBillService parser;
    private final AiAccessGuard access;
    private final AiConfirmationService confirmation;
    private final AiBudgetService budget;
    private final AiReportService report;
    private final LedgerDialogueService dialogue;
    private final LedgerBatchDialogue batch;
    private final AssetMapper assets;
    private final BillCategoryMapper categories;
    public record ParseRequest(Integer bookId, BillType type, String text) {}
    public record ReportRequest(Integer bookId, String month) {}

    private Integer userId() { return Integer.valueOf(TokenValidator.getUser().get("userId")); }

    @GetMapping("/context")
    public Response<?> context(@RequestParam Integer bookId, @RequestParam BillType type) {
        access.requireBook(userId(), bookId);
        return new Response<>(200, "候选数据", Map.of("assets", assets.selectAssetByUserId(userId()),
            "categories", categories.selectBillCategoryByBookType(bookId, type)));
    }

    @PostMapping("/parse")
    public Response<AiParseBillResponse> parse(@RequestBody ParseRequest request) {
        return new Response<>(200, "草稿已生成，请确认后保存",
            parser.parseBill(userId(), request.bookId(), request.type(), request.text()));
    }

    @PostMapping("/conversation/turn")
    public Response<LedgerDialogueService.Reply> turn(@RequestBody LedgerDialogueService.Turn request) {
        return new Response<>(200, "对话已更新", dialogue.turn(userId(), request));
    }

    @PostMapping("/conversation/cancel")
    public Response<Void> cancel(@RequestBody LedgerDialogueService.Cancel request) {
        dialogue.cancel(userId(), request);
        return new Response<>(200, "对话已取消", null);
    }

    @PostMapping("/confirm")
    public Response<Confirmation> confirm(@RequestBody AiConfirmationService.Draft draft) {
        return new Response<>(200, "已保存", confirmation.confirm(userId(), draft));
    }

    @PostMapping("/batch/turn")
    public Response<LedgerBatchDialogue.Reply> batchTurn(@RequestBody LedgerBatchDialogue.Turn request) {
        return new Response<>(200, "已整理", batch.turn(userId(), request));
    }

    @PostMapping("/batch/confirm")
    public Response<LedgerBatchDialogue.Saved> batchConfirm(@RequestBody LedgerBatchDialogue.Confirm request) {
        return new Response<>(200, "已保存", batch.confirm(userId(), request));
    }

    @GetMapping("/budget-alerts")
    public Response<BudgetOverview> alerts(@RequestParam Integer bookId) {
        return new Response<>(200, "预算检查完成", budget.overview(userId(), bookId));
    }

    @PostMapping("/monthly-report")
    public Response<MonthlyReport> monthly(@RequestBody ReportRequest request) {
        return new Response<>(200, "月报已生成", report.generate(userId(), request.bookId(), request.month()));
    }
}
