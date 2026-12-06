package com.ledger.service.excep.ai;

import com.ledger.service.excep.BaseException;

/**
 * AI返回格式异常
 */
public class AiResponseFormatException extends BaseException {
    public AiResponseFormatException(String message) {
        super(message);
    }
}
