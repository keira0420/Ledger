package com.ledger.service.excep.ai;

import com.ledger.service.excep.BaseException;

/**
 * AI解析资产失败异常
 */
public class AiAssetNotFoundException extends BaseException {
    public AiAssetNotFoundException(String message) {
        super(message);
    }
}
