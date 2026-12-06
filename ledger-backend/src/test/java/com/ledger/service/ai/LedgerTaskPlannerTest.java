package com.ledger.service.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import com.ledger.type.BillType;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static com.ledger.service.ai.LedgerTaskPlanner.Action.*;

class LedgerTaskPlannerTest {
    private final AiModelGateway gateway = mock(AiModelGateway.class);
    private final ObjectMapper json = new ObjectMapper();

    private LedgerTaskPlanner.Observation observation(List<LedgerKnowledge.Source> sources) {
        return new LedgerTaskPlanner.Observation(BillType.支出, "吃了午饭", false, false, true,
                List.of(LOOKUP_ACCOUNTS, LOOKUP_CATEGORIES, COLLECT_FIELDS), 2, 12,
                false, false, false, sources);
    }

    @Test
    void localPlannerAsksForMissingAmountWithoutCallingModel() {
        var planner = new LedgerTaskPlanner(gateway, json, "rules");
        var decision = planner.choose(observation(List.of()), List.of(ASK_AMOUNT, ASK_OUT_ACCOUNT));
        assertEquals(ASK_AMOUNT, decision.action());
        verifyNoInteractions(gateway);
    }

    @Test
    void mockModelCanChooseAllowedActionUsingObservedToolResult() {
        var planner = new LedgerTaskPlanner(gateway, json, "model");
        when(gateway.plan(anyString(), anyString())).thenAnswer(call -> {
            String context = call.getArgument(1);
            return context.contains("account-scope") ? "{\"action\":\"ASK_OUT_ACCOUNT\"}" : "{\"action\":\"ASK_AMOUNT\"}";
        });
        var choices = List.of(ASK_AMOUNT, ASK_OUT_ACCOUNT);
        assertEquals(ASK_AMOUNT, planner.choose(observation(List.of()), choices).action());
        var source = new LedgerKnowledge.Source("account-scope", "可用账户", "选自己的账户");
        assertEquals(new LedgerTaskPlanner.Decision(ASK_OUT_ACCOUNT, "MODEL"),
                planner.choose(observation(List.of(source)), choices));
        verify(gateway, times(2)).plan(anyString(), anyString());
    }

    @Test
    void rejectsEarlyDraftAndUnknownWriteActionFromMockModel() {
        var planner = new LedgerTaskPlanner(gateway, json, "model");
        when(gateway.plan(anyString(), anyString())).thenReturn("{\"action\":\"PREPARE_DRAFT\"}",
                "{\"action\":\"WRITE_LEDGER\"}");
        var choices = List.of(ASK_AMOUNT, ASK_OUT_ACCOUNT);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertEquals(new LedgerTaskPlanner.Decision(ASK_AMOUNT, "RULE_FALLBACK"),
                    planner.choose(observation(List.of()), choices));
        }
    }

    @Test
    void mandatorySingleActionNeedsNoModelCall() {
        var planner = new LedgerTaskPlanner(gateway, json, "model");
        assertEquals(new LedgerTaskPlanner.Decision(LOOKUP_ACCOUNTS, "POLICY"),
                planner.choose(observation(List.of()), List.of(LOOKUP_ACCOUNTS)));
        verifyNoInteractions(gateway);
    }

    @Test
    void knowledgeReturnsRankedSourcesAndLeavesUnknownQuestionsEmpty() {
        var knowledge = new LedgerKnowledge(json);
        assertEquals("transfer-fee", knowledge.search("转账手续费怎么扣？").getFirst().id());
        assertEquals("refund-origin", knowledge.search("退款怎么登记？").getFirst().id());
        assertTrue(knowledge.search("明天天气怎么样？").isEmpty());
    }
}
