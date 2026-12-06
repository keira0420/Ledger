package com.ledger.service.excep.ai;

import com.ledger.service.excep.BaseException;

/**
 * AI解析限流异常
 */
public class AiRateLimitException extends BaseException {
    public AiRateLimitException(String message) {
        super(message);
    }
}
