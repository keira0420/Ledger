package com.ledger.service.excep.ai;

import com.ledger.service.excep.BaseException;

/**
 * AI调用异常
 */
public class AiInvokeException extends BaseException {
    public AiInvokeException(String message) {
        super(message);
    }
}
