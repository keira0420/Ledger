package com.ledger.service.excep.ai;

import com.ledger.service.excep.BaseException;

/**
 * AI调用超时异常
 */
public class AiTimeoutException extends BaseException {
    public AiTimeoutException(String message) {
        super(message);
    }
}
