package com.ledger.service.excep.ai;

import com.ledger.service.excep.BaseException;

/**
 * AI解析分类失败异常
 */
public class AiCategoryNotFoundException extends BaseException {
    public AiCategoryNotFoundException(String message) {
        super(message);
    }
}
