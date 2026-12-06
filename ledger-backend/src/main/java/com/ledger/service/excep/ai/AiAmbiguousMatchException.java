package com.ledger.service.excep.ai;

import com.ledger.service.excep.BaseException;

/**
 * AI解析结果歧义异常
 */
public class AiAmbiguousMatchException extends BaseException {
    public AiAmbiguousMatchException(String message) {
        super(message);
    }
}
