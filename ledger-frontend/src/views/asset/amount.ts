const MAX_ASSET_AMOUNT = 99_999_999.99;
const LIMIT = "99,999,999.99";

export function assetAmountError(value: number, field: string, allowNegative = false) {
    const minimum = allowNegative ? -MAX_ASSET_AMOUNT : 0;
    if (value < minimum || value > MAX_ASSET_AMOUNT) {
        return allowNegative ? `${field}的绝对值最多 ${LIMIT} 元。` : `${field}须在 0 到 ${LIMIT} 元之间。`;
    }
    return Number(value.toFixed(2)) !== value ? `${field}最多保留两位小数。` : "";
}
