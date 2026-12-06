import http from "@/utils/http";
import type {Asset} from "@/interface";
import request from "@/utils/request";

export type NewAsset = Pick<Asset, "assetName" | "balance" | "type" | "inTotal" | "svg">
    & Partial<Pick<Asset, "billDate" | "repayDate" | "quota">>;

function addAsset(params: NewAsset) {
    return request({method: "post", url: "/asset/asset", data: params, skipErrorMessage: true});
}

function getAllAsset(): any {
    return http.get("asset/all", null);
}

function getAssetApi(params: { id: number }): any {
    return http.get("asset/asset", params);
}

function getDayStatistic(params: { startTime: string, endTime: string }): any {
    return http.get("asset/day-statistic", params);
}

function updateAsset(params: Partial<NewAsset> & { assetId: number }) {
    return request({method: "patch", url: "/asset/asset", data: params, skipErrorMessage: true});
}

function deleteAsset(params: { id: number }) {
    return request({method: "delete", url: "/asset/asset", params, skipErrorMessage: true});
}

export {addAsset, getAllAsset, getAssetApi, getDayStatistic, updateAsset, deleteAsset};
